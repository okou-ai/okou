import { afterEach, expect, it, vi } from "vitest";
import { frameJson } from "../../__tests__/test-node";
import { NodeTunnelError } from "../../session";
import { connectNodeTunnelV3 } from "../client";
import { LocalBridgeResponseError, probeLoopback } from "../loopback";

afterEach(() => {
  vi.unstubAllGlobals();
});

const uploadLimit = 1024 * 1024;

function installBridge() {
  const key = crypto.randomUUID();
  const nonce = crypto.randomUUID();
  const commands: unknown[] = [];
  const proof = {
    nonce,
    hostId: crypto.randomUUID(),
    signature: "a".repeat(86),
  };
  const network = { direct: true, rttMs: 1, homeRelay: null, pathRelay: null };
  const ready = { session: crypto.randomUUID(), key, network };

  class Socket {
    static OPEN = 1;
    static CLOSING = 2;
    static control: Socket;
    static data: Socket;
    static onStream?: () => void;
    static replies: ArrayBuffer[] = [];
    id = crypto.randomUUID();
    replyToDial = true;
    tickets: unknown[] = [];
    readyState = 1;
    bufferedAmount = 0;
    frames: Uint8Array[] = [];
    onopen?: () => void;
    onclose?: (event: Pick<CloseEvent, "wasClean" | "code" | "reason">) => void;
    onmessage?: (event: MessageEvent) => void;
    onerror?: () => void;
    onFull?: () => void;

    constructor(url: string) {
      expect(url).toBe("ws://127.0.0.1:18443/v3/window");
      queueMicrotask(() => {
        this.onopen?.();
      });
    }

    receive(data: ArrayBuffer | string) {
      this.onmessage?.(new MessageEvent("message", { data }));
    }

    peerClose(code = 1000, reason = "") {
      this.onclose?.({ wasClean: true, code, reason });
    }

    send(value: string | Uint8Array) {
      if (typeof value !== "string") {
        this.frames.push(value);
        this.bufferedAmount += value.byteLength;
        if (this.bufferedAmount >= uploadLimit) this.onFull?.();
        const reply = Socket.replies.shift();
        if (reply) this.receive(reply);
        return;
      }
      const message: unknown = JSON.parse(value);
      if (typeof message === "string") commands.push(message);
      else if (message && typeof message === "object") {
        if ("challenge" in message) {
          Socket.control = this;
          this.receive(JSON.stringify(proof));
        }
        if ("ticket" in message) {
          this.tickets.push(message.ticket);
          if (this.replyToDial) this.receive(JSON.stringify(ready));
        }
        if ("session" in message && message.session === ready.session) {
          Socket.data = this;
          if (Socket.onStream) Socket.onStream();
          else this.receive(JSON.stringify({ key, id: this.id }));
        }
      }
    }

    close() {
      this.readyState = 3;
    }
  }
  vi.stubGlobal("location", { origin: "https://app.okou.ai" });
  vi.stubGlobal("WebSocket", Socket);
  const grant = {
    bridgeNonce: nonce,
    ticket: "test",
    ticketExp: 123,
    target: {
      nodeId: crypto.randomUUID(),
      endpointId: "a".repeat(64),
      directAddrs: [],
      relayUrls: [],
    },
  };
  function connect(
    loopback: Awaited<ReturnType<typeof probeBridge>>,
    signal: AbortSignal,
  ) {
    return connectNodeTunnelV3({
      connect: grant,
      client: { kind: "web", version: "test" },
      signal,
      loopback,
      pureBrowserDialer() {
        throw new Error("Unexpected browser dial");
      },
    });
  }
  return { Socket, grant, commands, connect };
}

async function probeBridge(signal = new AbortController().signal) {
  const probe = await probeLoopback(signal);
  if (!probe) throw new Error("Bridge unavailable");
  return probe;
}

async function openStream() {
  const { Socket, grant, commands } = installBridge();
  using probe = await probeBridge();
  const link = await probe.dial(grant);
  const stream = (await link.open()).body();
  const { data, control } = Socket;
  return { stream, link, data, control, id: data.id, commands };
}

it.each([
  ["EOF", "Local bridge closed before replying"],
  ["binary", "Local bridge sent a binary reply"],
] as const)(
  "discards the socket after %s and accepts a fresh ticket",
  async (kind, message) => {
    const { Socket, grant } = installBridge();
    using probe = await probeBridge();
    const broken = Socket.control;
    broken.replyToDial = false;
    const pending = probe.dial(grant);
    if (kind === "EOF") broken.onerror?.();
    else broken.receive(new ArrayBuffer(1));
    await expect(pending).rejects.toBeInstanceOf(LocalBridgeResponseError);
    await expect(pending).rejects.toMatchObject({ message });
    expect(broken.readyState).toBe(3);

    using next = await probeBridge();
    const link = await next.dial({ ...grant, ticket: "fresh" });
    expect(Socket.control.tickets).toEqual(["fresh"]);
    expect(broken.tickets).toEqual(["test"]);
    link.close("done");
  },
);

it.each([
  "ticket_invalid",
  "handshake_failed",
  "connection_failed",
  "dial_timeout",
])(
  "surfaces the local dial failure %s through the control acquisition",
  async (reason) => {
    const { Socket, connect } = installBridge();
    const signal = new AbortController().signal;
    using probe = await probeBridge(signal);
    Socket.control.replyToDial = false;
    const pending = connect(probe, signal);
    Socket.control.peerClose(4000, reason);
    await expect(pending).rejects.toBeInstanceOf(LocalBridgeResponseError);
    await expect(pending).rejects.toMatchObject({
      code: reason,
      message: `Local bridge dial failed (${reason})`,
    });
  },
);

it.each(["closing", "closed"])(
  "keeps the authorization timeout when the socket is %s as the API grant arrives",
  async (state) => {
    const { Socket, grant } = installBridge();
    using probe = await probeBridge();
    const control = Socket.control;
    control.readyState = Socket.CLOSING;
    if (state === "closed") control.peerClose(4000, "authorization_timeout");
    const pending = probe.dial(grant);
    if (state === "closing") control.peerClose(4000, "authorization_timeout");
    await expect(pending).rejects.toMatchObject({
      code: "authorization_timeout",
    });
    expect(control.tickets).toEqual([]);
  },
);

it.each([
  [4000, "private peer text"],
  [1000, "ticket_invalid"],
] as const)(
  "keeps an unrecognized close generic (%i)",
  async (code, reason) => {
    const { Socket, grant } = installBridge();
    using probe = await probeBridge();
    Socket.control.replyToDial = false;
    const pending = probe.dial(grant);
    Socket.control.peerClose(code, reason);
    await expect(pending).rejects.toMatchObject({
      code: "internal",
      message: "Local bridge closed before replying",
    });
  },
);

it.each(["bridge", "caller"])(
  "distinguishes the %s closing the link before a stream acknowledgement",
  async (source) => {
    const { Socket, grant } = installBridge();
    using probe = await probeBridge();
    const link = await probe.dial(grant);
    Socket.onStream = () => {
      if (source === "bridge") Socket.control.onerror?.();
      else link.close("cancelled");
    };
    const opened = link.open();
    if (source === "bridge") {
      await expect(opened).rejects.toBeInstanceOf(LocalBridgeResponseError);
    } else {
      await expect(opened).rejects.toMatchObject({ name: "AbortError" });
    }
    expect(link.streamCount).toBe(0);
    expect(Socket.control.readyState).toBe(3);
    expect(Socket.data.readyState).toBe(3);
  },
);

it.each(["bridge", "caller"])(
  "reports who interrupted session startup before the control stream acknowledgement (%s)",
  async (source) => {
    const { Socket, connect } = installBridge();
    const owner = new AbortController();
    using loopback = await probeBridge(owner.signal);
    const requested = new Promise<void>((resolve) => {
      Socket.onStream = resolve;
    });
    const connecting = connect(loopback, owner.signal);

    await requested;
    if (source === "bridge") {
      Socket.control.onerror?.();
      await expect(connecting).rejects.toBeInstanceOf(LocalBridgeResponseError);
    } else {
      owner.abort();
      await expect(connecting).rejects.toBe(owner.signal.reason);
    }
    expect(Socket.control.readyState).toBe(3);
    expect(Socket.data.readyState).toBe(3);
  },
);

async function openSessionStream(target = "svc:resources") {
  const { Socket, grant, connect } = installBridge();
  const signal = new AbortController().signal;
  using loopback = await probeBridge(signal);
  Socket.replies.push(
    frameJson({
      type: "welcome",
      version: 3,
      nodeId: grant.target.nodeId,
      endpointId: grant.target.endpointId,
      kind: "standalone",
      nodeVersion: "1.27.0",
      services: ["svc:control"],
      limits: { maxStreams: 8 },
      sessionId: crypto.randomUUID(),
      ticketExp: grant.ticketExp,
    }).buffer,
    frameJson({ type: "opened" }).buffer,
  );
  const { session } = await connect(loopback, signal);
  const controlStream = Socket.data;
  const stream = await session.openStream(target);
  return {
    session,
    bridge: Socket.control,
    data: Socket.data,
    controlStream,
    reading: stream.readable.getReader().read(),
  };
}

it.each([
  ["bridge", "session_ended"],
  ["bridge", "connection_closed"],
  ["data", "connection_closed"],
  ["data", "stream_reset"],
  ["data", "forward_failed"],
] as const)(
  "identifies a %s interruption from the node (%s)",
  async (socket, cause) => {
    const connection = await openSessionStream("svc:terminal");
    connection[socket].peerClose(4001, cause);
    connection.session.close();
    await expect(connection.reading).rejects.toMatchObject({
      code: "internal",
      diagnostics: { service: "svc:terminal", cause },
    });
  },
);

it.each([
  ["data", 4001, "private peer detail", "stream_closed"],
  ["data", 4001, "session_ended", "stream_closed"],
  ["bridge", 4001, "stream_reset", "bridge_closed"],
  ["data", 4000, "ticket_expired", "stream_closed"],
  ["bridge", 1000, "connection_closed", "bridge_closed"],
] as const)(
  "ignores untrusted close details on %s (%i, %s)",
  async (socket, code, reason, cause) => {
    const connection = await openSessionStream("svc:private-target");
    connection[socket].peerClose(code, reason);
    await expect(connection.reading).rejects.toMatchObject({
      message: "Local stream closed before FIN",
      diagnostics: { service: "unknown", cause },
    });
    connection.session.close();
  },
);

it("keeps the first socket loss when the bridge closes before the read resumes", async () => {
  const { data, bridge, reading } = await openSessionStream();
  data.onerror?.();
  bridge.peerClose(4001, "connection_closed");
  await expect(reading).rejects.toMatchObject({
    diagnostics: { service: "svc:resources", cause: "stream_disconnected" },
  });
});

it("identifies a rejected frame without recording its contents", async () => {
  const { data, session, reading } = await openSessionStream("svc:fs");
  data.receive(new ArrayBuffer(64 * 1024 + 1));
  await expect(reading).rejects.toMatchObject({
    diagnostics: { service: "svc:fs", cause: "stream_frame_rejected" },
  });
  session.close();
});

it("drains a queued FIN before processing a bridge interruption", async () => {
  const { data, bridge, reading } = await openSessionStream();
  data.receive(new ArrayBuffer(0));
  bridge.peerClose(4001, "session_ended");
  await expect(reading).resolves.toMatchObject({ done: true });
});

it.each([
  ["stream_reset", "control_stream_reset"],
  ["connection_closed", "connection_closed"],
  ["forward_failed", "control_forward_failed"],
  ["private peer detail", "control_stream_closed"],
  ["session_ended", "control_stream_closed"],
] as const)(
  "attributes a service interruption to the V3 control stream (%s)",
  async (reason, cause) => {
    const { controlStream, reading } = await openSessionStream();
    controlStream.peerClose(4001, reason);
    await expect(reading).rejects.toMatchObject({
      diagnostics: { service: "svc:resources", cause },
    });
  },
);

it.each([
  ["disconnect", "control_stream_disconnected"],
  ["FIN", "session_aborted"],
])(
  "reports an interrupted service download when the session control stream ends (%s)",
  async (event, cause) => {
    const { controlStream, reading } = await openSessionStream();
    if (event === "FIN") {
      controlStream.receive(new ArrayBuffer(0));
      controlStream.peerClose(4001, "forward_failed");
    } else {
      controlStream.onerror?.();
    }
    await expect(reading).rejects.toMatchObject({
      name: "NodeTunnelError",
      code: "internal",
      diagnostics: { service: "svc:resources", cause },
    });
  },
);

it("cancels a service read when the caller closes during renewal", async () => {
  const { session, reading } = await openSessionStream();
  const renewal = session.reauth("next");
  session.close();
  await expect(renewal).rejects.toBeInstanceOf(NodeTunnelError);
  await expect(reading).rejects.toMatchObject({ name: "AbortError" });
});

it("distinguishes the handshake deadline from caller cancellation", async () => {
  const { Socket, grant } = installBridge();
  const deadline = new AbortController();
  using _timeout = vi
    .spyOn(AbortSignal, "timeout")
    .mockReturnValueOnce(deadline.signal);
  using probe = await probeBridge();
  Socket.control.replyToDial = false;
  const pending = probe.dial(grant);
  deadline.abort();
  await expect(pending).rejects.toMatchObject({
    code: "timeout",
    message: "Local bridge handshake timed out",
  });
});

it("preserves caller cancellation while waiting for a bridge reply", async () => {
  const { Socket, grant } = installBridge();
  const owner = new AbortController();
  using probe = await probeBridge(owner.signal);
  Socket.control.replyToDial = false;
  const pending = probe.dial(grant);
  owner.abort();
  await expect(pending).rejects.toBe(owner.signal.reason);
});

it("requires the app origin and matching proof before sending a ticket", async () => {
  const { Socket, grant } = installBridge();
  vi.stubGlobal("location", { origin: "https://other.example" });
  await expect(
    probeLoopback(new AbortController().signal),
  ).resolves.toBeUndefined();
  vi.stubGlobal("location", { origin: "https://app.okou.ai" });
  using probe = await probeBridge();
  await expect(
    probe.dial({ ...grant, bridgeNonce: crypto.randomUUID() }),
  ).rejects.toMatchObject({
    code: "unauthorized",
  });
  expect(Socket.control.tickets).toEqual([]);
});

it("returns download credit while reading the response after an upload FIN", async () => {
  const { stream, data, id, commands } = await openStream();
  const writer = stream.writable.getWriter();
  await writer.write(Uint8Array.of(1));
  await writer.close();
  expect(data.frames).toEqual([Uint8Array.of(1), new Uint8Array()]);

  const reader = stream.readable.getReader();
  for (let i = 0; i < 16; i++) data.receive(Uint8Array.of(i).buffer);
  expect(commands).toEqual([]);
  for (let i = 0; i < 16; i++) {
    expect((await reader.read()).value).toEqual(Uint8Array.of(i));
    if (i === 7) expect(commands).toEqual([`ack:${id}`]);
  }
  data.receive(new ArrayBuffer(0));
  data.peerClose();
  expect((await reader.read()).done).toBe(true);
  expect(commands).toEqual([`ack:${id}`, `ack:${id}`]);
});

async function blockedUpload() {
  const context = await openStream();
  const full = new Promise<void>((resolve) => {
    context.data.onFull = resolve;
  });
  const writing = context.stream.writable
    .getWriter()
    .write(new Uint8Array(2 * uploadLimit));
  await full;
  return { ...context, writing };
}

it("cancels both directions with one reset during a backpressured upload", async () => {
  const { stream, data, id, commands, writing } = await blockedUpload();
  const reading = stream.readable.getReader().read();
  stream.reset("cancelled", "closed");
  stream.reset("cancelled", "aborted");
  await Promise.all([
    expect(reading).rejects.toMatchObject({ name: "AbortError" }),
    expect(writing).rejects.toMatchObject({ name: "AbortError" }),
  ]);
  expect(data.bufferedAmount).toBe(uploadLimit);
  expect(commands).toEqual([id]);
});

it("preserves a socket failure before FIN across caller cleanup", async () => {
  const { stream, link, data, commands, id } = await openStream();
  const reading = stream.readable.getReader().read();
  data.onerror?.();
  stream.reset("cancelled", "cleanup");
  link.close("done");
  await expect(reading).rejects.toBeInstanceOf(NodeTunnelError);
  await expect(reading).rejects.toMatchObject({ code: "internal" });
  expect(commands).toEqual([id]);
});

it.each(["control", "data"] as const)(
  "rejects a clean %s socket close before FIN",
  async (socket) => {
    const connection = await openStream();
    const reading = connection.stream.readable.getReader().read();
    connection[socket].peerClose();
    await expect(reading).rejects.toMatchObject({
      name: "NodeTunnelError",
      code: "internal",
    });
  },
);

it("resets a stream that receives text in place of binary data", async () => {
  const { stream, data, commands, id } = await openStream();
  const reading = stream.readable.getReader().read();
  data.receive("unexpected");
  await expect(reading).rejects.toMatchObject({ code: "protocol_error" });
  expect(commands).toEqual([id]);
});

it("releases a blocked stream when the session closes", async () => {
  const { stream, link, data, writing } = await blockedUpload();
  const reading = stream.readable.getReader().read();
  link.close("done");
  await Promise.all([
    expect(reading).rejects.toMatchObject({ name: "AbortError" }),
    expect(writing).rejects.toMatchObject({ name: "AbortError" }),
  ]);
  expect(data.readyState).toBe(3);
  expect(link.streamCount).toBe(0);
});
