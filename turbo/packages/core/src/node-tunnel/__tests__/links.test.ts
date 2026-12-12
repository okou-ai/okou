import { createServer, type AddressInfo, type Socket } from "node:net";
import { afterEach, describe, expect, it } from "vitest";
import { WebSocketServer, type WebSocket as PeerSocket } from "ws";
import {
  FRAME,
  MAX_FRAME_PAYLOAD_BYTES,
  STREAM_WINDOW_BYTES,
  decodeFrame,
  decodeUint32,
  encodeFrame,
  encodeJson,
  encodeUint32,
  type TunnelFrame,
} from "../frames";
import {
  RelayWakeTimeoutError,
  openLoopbackTunnel,
  openRelayTunnel,
  openWokenRelayTunnel,
  type NodeTunnelPipeGrant,
} from "../index";
import { LoopbackLink, RelayLink, type TunnelLink } from "../links";

const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const CLIENT = { kind: "cli", version: "test" } as const;
const WELCOME = {
  type: "welcome",
  version: 1,
  nodeId: NODE_ID,
  kind: "desktop",
  nodeVersion: "1.8.0",
  services: ["svc:fs"],
  limits: {
    maxStreams: 128,
    maxFramePayload: MAX_FRAME_PAYLOAD_BYTES,
    streamWindow: STREAM_WINDOW_BYTES,
    connectionWindow: STREAM_WINDOW_BYTES,
  },
  sessionId: "session-1",
  ticketExp: 1_767_225_300,
};
const encoder = new TextEncoder();
const decoder = new TextDecoder();

function data(value: string): Uint8Array<ArrayBuffer> {
  return encodeFrame(FRAME.DATA, 1, encoder.encode(value));
}

function text(frame: TunnelFrame): string {
  return decoder.decode(frame.payload);
}

/** One WebSocket the client dialed, seen from the far end. */
class Peer {
  /** Frames the client sent on this socket. */
  readonly frames: TunnelFrame[] = [];
  /** Relay control messages the client sent, other than its pings. */
  readonly notices: string[] = [];
  readonly closed: Promise<{ code: number; reason: string }>;
  private readonly listeners: Array<() => void> = [];
  private nextSeq = 0;

  constructor(
    private readonly socket: PeerSocket,
    answersPings: () => boolean,
  ) {
    this.closed = new Promise((resolve) => {
      socket.once("close", (code: number, reason: Buffer) => {
        resolve({ code, reason: reason.toString() });
      });
    });
    socket.on("message", (raw: Buffer, isBinary: boolean) => {
      if (isBinary) {
        const frame = decodeFrame(new Uint8Array(raw));
        if (frame) this.frames.push(frame);
      } else if (raw.toString() !== "ping") {
        this.notices.push(raw.toString());
      } else if (answersPings()) {
        socket.send("pong");
      }
      for (const listener of this.listeners.splice(0)) listener();
    });
  }

  /** Waits until `check` finds something, looking again on every message. */
  async until<T>(check: () => T | undefined): Promise<T> {
    let found = check();
    while (found === undefined) {
      await new Promise<void>((resolve) => {
        this.listeners.push(resolve);
      });
      found = check();
    }
    return found;
  }

  /** The first frame from the client that matches. */
  frame(match: (frame: TunnelFrame) => boolean): Promise<TunnelFrame> {
    return this.until(() => {
      return this.frames.find(match);
    });
  }

  /** What the client has sent as DATA so far: sequence number and text. */
  dataFrames(): Array<[number, string]> {
    return this.frames
      .filter((frame) => {
        return frame.type === FRAME.DATA;
      })
      .map((frame) => {
        return [frame.seq, text(frame)];
      });
  }

  /** The relay's pairing notice, then the node's RESUME with its count. */
  pair(nodeReceived = 0): void {
    this.socket.send(JSON.stringify({ type: "paired" }));
    this.socket.send(encodeFrame(FRAME.RESUME, 0, encodeUint32(nodeReceived)));
  }

  /** A DATA frame from the node, with the next sequence number or `seq`. */
  sendData(value: string, seq = this.nextSeq): void {
    if (seq === this.nextSeq) this.nextSeq += 1;
    this.socket.send(encodeFrame(FRAME.DATA, 1, encoder.encode(value), seq));
  }

  ack(count: number): void {
    this.socket.send(encodeFrame(FRAME.ACK, 0, encodeUint32(count)));
  }

  /** Answers the client's hello the way a node does. */
  async welcome(): Promise<void> {
    await this.frame((frame) => {
      return frame.type === FRAME.CONTROL;
    });
    this.socket.send(
      encodeFrame(FRAME.CONTROL, 0, encodeJson(WELCOME), this.nextSeq),
    );
    this.nextSeq += 1;
  }

  sendRaw(message: string | Uint8Array): void {
    this.socket.send(message);
  }

  /** Ends the socket with a close frame, as the relay or node does. */
  close(code: number, reason: string): void {
    this.socket.close(code, reason);
  }

  /** Cuts the connection without a close frame, as a network failure does. */
  drop(): void {
    this.socket.terminate();
  }
}

/** A WebSocket endpoint standing in for the pipe relay or the local node. */
async function listen() {
  const wss = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  const peers: Peer[] = [];
  const arrivals: Array<() => void> = [];
  const behavior = { answersPings: true };
  wss.on("connection", (socket) => {
    peers.push(
      new Peer(socket, () => {
        return behavior.answersPings;
      }),
    );
    for (const arrived of arrivals.splice(0)) arrived();
  });
  await new Promise<void>((resolve) => {
    wss.once("listening", resolve);
  });
  const { port } = wss.address() as AddressInfo;
  return {
    port,
    url: `ws://127.0.0.1:${port}`,
    behavior,
    /** The nth socket the client dialed; 0 is the first. */
    async peer(index: number): Promise<Peer> {
      let peer = peers[index];
      while (!peer) {
        await new Promise<void>((resolve) => {
          arrivals.push(resolve);
        });
        peer = peers[index];
      }
      return peer;
    },
    /** Drops every socket and stops listening. */
    async stop(): Promise<void> {
      for (const client of wss.clients) client.terminate();
      await new Promise<void>((resolve) => {
        wss.close(() => {
          resolve();
        });
      });
    },
  };
}

/** A TCP port that accepts connections but never answers the upgrade. */
async function listenWithoutAnswering() {
  const sockets = new Set<Socket>();
  const server = createServer((socket) => {
    sockets.add(socket);
  });
  await new Promise<void>((resolve) => {
    server.listen(0, "127.0.0.1", resolve);
  });
  return {
    port: (server.address() as AddressInfo).port,
    async stop(): Promise<void> {
      for (const socket of sockets) socket.destroy();
      await new Promise<void>((resolve) => {
        server.close(() => {
          resolve();
        });
      });
    },
  };
}

/** Collects what a link delivers and lets a test wait for it. */
function inboxOf(link: TunnelLink) {
  const frames: TunnelFrame[] = [];
  const listeners: Array<() => void> = [];
  link.onFrame = (frame) => {
    frames.push(frame);
    for (const listener of listeners.splice(0)) listener();
  };
  return {
    /** The text of each delivered frame once `count` have arrived. */
    async texts(count: number): Promise<string[]> {
      while (frames.length < count) {
        await new Promise<void>((resolve) => {
          listeners.push(resolve);
        });
      }
      return frames.map(text);
    },
  };
}

const cleanups: Array<() => void | Promise<void>> = [];

afterEach(async () => {
  for (const cleanup of cleanups.splice(0).reverse()) await cleanup();
});

async function startRelay() {
  const relay = await listen();
  cleanups.push(() => {
    return relay.stop();
  });
  return relay;
}

/** Opens a relay link whose node end pairs right away. */
async function openPaired(
  relay: Awaited<ReturnType<typeof listen>>,
  options: Parameters<typeof RelayLink.open>[2] = {},
) {
  const opening = RelayLink.open(
    relay.url,
    new AbortController().signal,
    options,
  );
  const peer = await relay.peer(0);
  peer.pair();
  const link = await opening;
  cleanups.push(() => {
    link.close("test finished");
  });
  return { link, peer };
}

describe("relay link", () => {
  it("rejects an open aborted while the relay connection is still being set up", async () => {
    // The relay accepts TCP but never answers the WebSocket upgrade.
    const relay = await listenWithoutAnswering();
    cleanups.push(() => {
      return relay.stop();
    });
    const controller = new AbortController();
    const opening = RelayLink.open(
      `ws://127.0.0.1:${relay.port}/pipe`,
      controller.signal,
    );
    const reason = new Error("user aborted");
    controller.abort(reason);
    await expect(opening).rejects.toBe(reason);
  });

  it("numbers the frames it sends and acknowledges the ones it receives", async () => {
    const relay = await startRelay();
    const { link, peer } = await openPaired(relay, { heartbeatIntervalMs: 20 });
    const inbox = inboxOf(link);

    // Pairing starts with what each end has received so far: nothing.
    const resume = await peer.frame((frame) => {
      return frame.type === FRAME.RESUME;
    });
    expect(decodeUint32(resume.payload)).toBe(0);

    link.send(data("a"));
    link.send(data("b"));
    await peer.frame((frame) => {
      return frame.type === FRAME.DATA && frame.seq === 1;
    });
    expect(peer.dataFrames()).toStrictEqual([
      [0, "a"],
      [1, "b"],
    ]);

    peer.sendData("x");
    peer.sendData("y");
    await expect(inbox.texts(2)).resolves.toStrictEqual(["x", "y"]);

    // The heartbeat tells the node how far the client has read.
    const ack = await peer.frame((frame) => {
      return frame.type === FRAME.ACK && decodeUint32(frame.payload) === 2;
    });
    expect(ack.streamId).toBe(0);
  });

  it("stops taking DATA when its replay buffer is full until the node acknowledges", async () => {
    const relay = await startRelay();
    const { link, peer } = await openPaired(relay);

    const payload = new Uint8Array(MAX_FRAME_PAYLOAD_BYTES);
    let sent = 0;
    while (link.hasRoom()) {
      link.send(encodeFrame(FRAME.DATA, 1, payload));
      sent += 1;
    }
    let roomAgain = false;
    const waiting = link.waitForRoom().then(() => {
      roomAgain = true;
    });
    await peer.frame((frame) => {
      return frame.type === FRAME.DATA && frame.seq === sent - 1;
    });
    expect(roomAgain).toBe(false);

    peer.ack(sent);
    await waiting;
    expect(link.hasRoom()).toBe(true);
  });

  it("resumes after the connection drops: replays what the node missed and skips what it already has", async () => {
    const relay = await startRelay();
    const { link, peer: first } = await openPaired(relay);
    const inbox = inboxOf(link);

    link.send(data("a"));
    link.send(data("b"));
    await first.frame((frame) => {
      return frame.type === FRAME.DATA && frame.seq === 1;
    });
    first.sendData("x");
    await inbox.texts(1);

    first.drop();
    // Sent while the relay is away; it waits in the replay buffer.
    link.send(data("c"));

    // The client dials again. The node got "a" only before the drop.
    const second = await relay.peer(1);
    second.pair(1);
    const resume = await second.frame((frame) => {
      return frame.type === FRAME.RESUME;
    });
    expect(decodeUint32(resume.payload)).toBe(1);
    await second.frame((frame) => {
      return frame.type === FRAME.DATA && frame.seq === 2;
    });
    expect(second.dataFrames()).toStrictEqual([
      [1, "b"],
      [2, "c"],
    ]);

    // The node replays one frame the client has, then continues. A frame
    // past a gap is dropped until the one before it arrives.
    second.sendData("x", 0);
    second.sendData("y", 1);
    second.sendData("gap", 3);
    second.sendData("z", 2);
    await expect(inbox.texts(3)).resolves.toStrictEqual(["x", "y", "z"]);
  });

  it("redials when the relay goes silent", async () => {
    const relay = await startRelay();
    relay.behavior.answersPings = false;
    const { link, peer: first } = await openPaired(relay, {
      heartbeatIntervalMs: 10,
      relaySilenceTimeoutMs: 40,
    });

    // No pong and no frames: the client gives this socket up.
    await expect(first.closed).resolves.toMatchObject({ code: 4000 });
    relay.behavior.answersPings = true;

    const second = await relay.peer(1);
    second.pair();
    link.send(data("after"));
    await second.frame((frame) => {
      return frame.type === FRAME.DATA;
    });
    expect(second.dataFrames()).toStrictEqual([[0, "after"]]);
  });

  it("ends for good on a terminal close code", async () => {
    const relay = await startRelay();
    const { link, peer } = await openPaired(relay);

    peer.close(4410, "The other side left");

    await expect(link.closed).resolves.toBe("The other side left");
  });

  it("ends when the node acknowledges frames that were never sent, and tells the relay", async () => {
    const relay = await startRelay();
    const { link, peer } = await openPaired(relay);

    peer.ack(3);

    const reason = "Peer acknowledged frames that were never sent";
    await expect(link.closed).resolves.toBe(reason);
    const notice = await peer.until(() => {
      return peer.notices[0];
    });
    expect(JSON.parse(notice)).toStrictEqual({ type: "close", reason });
  });

  it("fails a session's pending work when the relay reports the pipe closed", async () => {
    const relay = await startRelay();
    const opening = openRelayTunnel({
      grant: {
        relayUrl: relay.url,
        pipeId: "pipe-1",
        sub: "org_test:user_test",
        port: 1,
        exp: 1_767_225_300,
        clientSig: "C".repeat(43),
      },
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: CLIENT,
      signal: new AbortController().signal,
    });
    const peer = await relay.peer(0);
    peer.pair();
    await peer.welcome();
    const session = await opening;
    cleanups.push(() => {
      session.close("test finished");
    });

    const stream = session.openStream("svc:fs");
    await peer.frame((frame) => {
      return frame.type === FRAME.OPEN;
    });
    peer.sendRaw(JSON.stringify({ type: "closed", reason: "Pipe expired" }));

    await expect(stream).rejects.toThrow("Pipe expired");
    await expect(session.closed).resolves.toBe("Pipe expired");
  });

  it("gives up when the node does not pair in time", async () => {
    const relay = await startRelay();

    await expect(
      RelayLink.open(relay.url, new AbortController().signal, {
        pairTimeoutMs: 30,
      }),
    ).rejects.toThrow("The node did not connect to the relay");

    // The client leaves the relay instead of holding the pipe open.
    const peer = await relay.peer(0);
    await peer.closed;
    expect(
      peer.notices.map((notice): unknown => {
        return JSON.parse(notice);
      }),
    ).toStrictEqual([
      { type: "close", reason: "Could not open the relay tunnel" },
    ]);
  });

  it("ends with an error when the relay stays unreachable past the reconnect deadline", async () => {
    const relay = await listen();
    const { link } = await openPaired(relay, { reconnectTimeoutMs: 50 });

    await relay.stop();

    await expect(link.closed).resolves.toMatch(
      /^Lost the pipe relay connection/,
    );
  });
});

/** Windows the test ends by hand, one per relay attempt. */
function manualWindows() {
  const running: Array<() => void> = [];
  const arrivals: Array<() => void> = [];
  return {
    elapse(this: void, _ms: number, signal: AbortSignal): Promise<void> {
      return new Promise<void>((resolve, reject) => {
        running.push(resolve);
        signal.addEventListener(
          "abort",
          () => {
            running.splice(running.indexOf(resolve), 1);
            reject(new Error("window cancelled"));
          },
          { once: true },
        );
        for (const arrived of arrivals.splice(0)) arrived();
      });
    },
    /** Ends the window of the attempt that is waiting now. */
    async expire(): Promise<void> {
      while (running.length === 0) {
        await new Promise<void>((resolve) => {
          arrivals.push(resolve);
        });
      }
      running.shift()?.();
    },
  };
}

/** Pipe grants for `relay`, numbered from `pipe-1` in request order. */
function pipeGrants(relay: Awaited<ReturnType<typeof listen>>) {
  const requested: string[] = [];
  return {
    requested,
    requestPipe(this: void): Promise<NodeTunnelPipeGrant> {
      const pipeId = `pipe-${requested.length + 1}`;
      requested.push(pipeId);
      return Promise.resolve({
        relayUrl: relay.url,
        pipeId,
        sub: "org_test:user_test",
        port: 1,
        exp: 1_767_225_300,
        clientSig: "C".repeat(43),
      });
    },
  };
}

describe("woken relay tunnel", () => {
  it("wakes the node again with a fresh pipe when a window passes without an answer", async () => {
    const relay = await startRelay();
    const pipes = pipeGrants(relay);
    const windows = manualWindows();
    const rewakes: Array<[number, number]> = [];
    const opening = openWokenRelayTunnel({
      requestPipe: pipes.requestPipe,
      windowsMs: [1000, 1000],
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: CLIENT,
      signal: new AbortController().signal,
      elapse: windows.elapse,
      onRewake: (attempt, total) => {
        rewakes.push([attempt, total]);
      },
    });

    // The node missed the first wake: nothing pairs on the first pipe.
    const missed = await relay.peer(0);
    await windows.expire();
    await missed.closed;

    const answered = await relay.peer(1);
    answered.pair();
    await answered.welcome();
    const session = await opening;
    cleanups.push(() => {
      session.close("test finished");
    });

    expect(session.welcome.nodeId).toBe(NODE_ID);
    expect(pipes.requested).toStrictEqual(["pipe-1", "pipe-2"]);
    expect(rewakes).toStrictEqual([[2, 2]]);
  });

  it("ends the open at once when a later pipe request fails", async () => {
    const relay = await startRelay();
    const pipes = pipeGrants(relay);
    const windows = manualWindows();
    const refused = new Error("Device access revoked");
    const opening = openWokenRelayTunnel({
      requestPipe: () => {
        return pipes.requested.length === 0
          ? pipes.requestPipe()
          : Promise.reject(refused);
      },
      windowsMs: [1000, 1000, 1000],
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: CLIENT,
      signal: new AbortController().signal,
      elapse: windows.elapse,
    });

    await relay.peer(0);
    await windows.expire();

    await expect(opening).rejects.toBe(refused);
    expect(pipes.requested).toStrictEqual(["pipe-1"]);
  });

  it("rejects with the caller's reason when the caller aborts while the node is being woken", async () => {
    const relay = await startRelay();
    const pipes = pipeGrants(relay);
    const controller = new AbortController();
    const opening = openWokenRelayTunnel({
      requestPipe: pipes.requestPipe,
      windowsMs: [1000, 1000],
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: CLIENT,
      signal: controller.signal,
      elapse: manualWindows().elapse,
    });
    const waiting = await relay.peer(0);

    const reason = new Error("user aborted");
    controller.abort(reason);

    await expect(opening).rejects.toBe(reason);
    await waiting.closed;
    expect(pipes.requested).toStrictEqual(["pipe-1"]);
  });

  it("fails with RelayWakeTimeoutError after the last window", async () => {
    const relay = await startRelay();
    const pipes = pipeGrants(relay);
    const windows = manualWindows();
    const opening = openWokenRelayTunnel({
      requestPipe: pipes.requestPipe,
      windowsMs: [1000, 1500],
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: CLIENT,
      signal: new AbortController().signal,
      elapse: windows.elapse,
    });

    await windows.expire();
    await windows.expire();

    await expect(opening).rejects.toBeInstanceOf(RelayWakeTimeoutError);
    await expect(opening).rejects.toMatchObject({
      totalMs: 2500,
      message: "The node did not connect to the relay within 3 s",
    });
    expect(pipes.requested).toStrictEqual(["pipe-1", "pipe-2"]);
  });
});

describe("loopback link", () => {
  // The two tests below assert only that the open settles. Which error it
  // settles with depends on the runtime: Node's WebSocket reports the socket
  // the link closes as a failed connection before the link's own reason.
  it("gives up when the port accepts the connection but never answers", async () => {
    const silent = await listenWithoutAnswering();
    cleanups.push(() => {
      return silent.stop();
    });

    await expect(
      LoopbackLink.open(silent.port, new AbortController().signal, 30),
    ).rejects.toThrow("Timed out connecting to the local node");
  });

  it("gives up when aborted while connecting", async () => {
    const silent = await listenWithoutAnswering();
    cleanups.push(() => {
      return silent.stop();
    });
    const controller = new AbortController();
    const opening = LoopbackLink.open(silent.port, controller.signal, 30_000);

    controller.abort(new Error("user aborted"));

    await expect(opening).rejects.toThrow("user aborted");
  });

  it("fails when nothing listens on the port", async () => {
    const gone = await listenWithoutAnswering();
    await gone.stop();

    await expect(
      LoopbackLink.open(gone.port, new AbortController().signal, 30_000),
    ).rejects.toThrow("Could not connect to the local node");
  });

  it("fails a session's pending work with the node's close reason", async () => {
    const node = await listen();
    cleanups.push(() => {
      return node.stop();
    });
    const opening = openLoopbackTunnel({
      port: node.port,
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: CLIENT,
      signal: new AbortController().signal,
      connectTimeoutMs: 30_000,
    });
    const peer = await node.peer(0);
    await peer.welcome();
    const session = await opening;
    cleanups.push(() => {
      session.close("test finished");
    });

    const stream = session.openStream("svc:fs");
    await peer.frame((frame) => {
      return frame.type === FRAME.OPEN;
    });
    peer.close(1000, "shutdown");

    await expect(stream).rejects.toThrow("shutdown");
    await expect(session.closed).resolves.toBe("shutdown");
  });

  it("closes on a message that is not a frame", async () => {
    const node = await listen();
    cleanups.push(() => {
      return node.stop();
    });
    const opening = LoopbackLink.open(
      node.port,
      new AbortController().signal,
      30_000,
    );
    const peer = await node.peer(0);
    const link = await opening;

    peer.sendRaw(new Uint8Array([FRAME.DATA, 0, 0]));

    await expect(link.closed).resolves.toBe("protocol_error");
  });
});
