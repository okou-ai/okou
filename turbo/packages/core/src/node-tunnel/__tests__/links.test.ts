import { createServer, type AddressInfo, type Socket } from "node:net";
import { GoAwayCode } from "@libp2p/yamux";
import { afterEach, describe, expect, it } from "vitest";
import { WebSocketServer, type WebSocket as PeerSocket } from "ws";
import { TestNode } from "./test-node";
import {
  RelayWakeTimeoutError,
  openLoopbackTunnel,
  openRelayTunnel,
  openWokenRelayTunnel,
  type NodeTunnelPipeGrant,
} from "../index";
import { LoopbackLink, RelayLink } from "../links";

const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const CLIENT = { kind: "cli", version: "test" } as const;
const WELCOME = {
  type: "welcome",
  version: 2,
  nodeId: NODE_ID,
  kind: "desktop",
  nodeVersion: "1.8.0",
  services: ["svc:fs"],
  limits: {
    maxStreams: 128,
  },
  sessionId: "session-1",
  ticketExp: 1_767_225_300,
};
class Peer {
  readonly closed: Promise<void>;
  readonly node: TestNode;
  pings = 0;
  goAway?: number;
  controlFin = false;
  constructor(
    private readonly socket: PeerSocket,
    answersPings: () => boolean,
  ) {
    this.closed = new Promise((resolve) => {
      socket.once("close", () => {
        resolve();
      });
    });
    this.node = new TestNode(
      (bytes) => {
        socket.send(bytes);
      },
      {
        control: () => {
          return WELCOME;
        },
      },
    );
    socket.on("message", (raw: Buffer, binary: boolean) => {
      if (!binary) {
        if (raw.toString() === "ping" && answersPings()) socket.send("pong");
        return;
      }
      // Observe Yamux control frames on the wire, separately from relay pings.
      if (raw.length === 12) {
        const type = raw[1];
        const flags = raw.readUInt16BE(2);
        const id = raw.readUInt32BE(4);
        if (type === 2 && flags === 1 && id === 0) this.pings++;
        if (type === 3 && id === 0) this.goAway = raw.readUInt32BE(8);
        if (flags === 4 && id === 1) this.controlFin = true;
      }
      this.node.onData(new Uint8Array(raw));
    });
  }
  pair() {
    this.socket.send(JSON.stringify({ type: "paired" }));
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
  it.each(["client", "host"] as const)(
    "starts Yamux RTT measurement after relay pairing (%s)",
    async (role) => {
      const relay = await startRelay();
      let accepted = false;
      const opening = RelayLink.open(relay.url, new AbortController().signal, {
        role,
        onConnected: () => {
          accepted = true;
        },
      });
      const peer = await relay.peer(0);
      await expect
        .poll(() => {
          return accepted;
        })
        .toBe(true);
      expect(peer.pings).toBe(0);
      peer.pair();
      const link = await opening;
      cleanups.push(() => {
        link.close("test finished");
      });
      await expect
        .poll(() => {
          return peer.pings;
        })
        .toBe(1);
    },
  );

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

  it("fails on a silent relay", async () => {
    const relay = await startRelay();
    relay.behavior.answersPings = false;
    const { link } = await openPaired(relay, {
      heartbeatIntervalMs: 10,
      relaySilenceTimeoutMs: 40,
    });
    await expect(link.closed).resolves.toBe("Relay stopped responding");
  });
  it("ends after a dropped socket", async () => {
    const { link, peer } = await openPaired(await startRelay());
    peer.drop();
    await expect(link.closed).resolves.toBe("link closed");
  });
  it("ends for good on a terminal close code", async () => {
    const relay = await startRelay();
    const { link, peer } = await openPaired(relay);

    peer.close(4410, "The other side left");

    await expect(link.closed).resolves.toBe("The other side left");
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
    const session = await opening;
    cleanups.push(() => {
      session.close("test finished");
    });

    const stream = session.openStream("svc:fs");
    await expect
      .poll(() => {
        return peer.node.opens;
      })
      .toHaveLength(1);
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
    ).rejects.toThrow("Timed out waiting for the node to pair");

    // The client leaves the relay instead of holding the pipe open.
    const peer = await relay.peer(0);
    await peer.closed;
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
  async function openSession() {
    const node = await listen();
    cleanups.push(node.stop);
    const session = await openLoopbackTunnel({
      port: node.port,
      ticket: "ticket",
      expectedNodeId: NODE_ID,
      client: CLIENT,
      signal: new AbortController().signal,
      connectTimeoutMs: 30_000,
    });
    cleanups.push(() => {
      session.close("test finished");
    });
    return { session, peer: await node.peer(0) };
  }

  it("measures RTT and ends an idle session with FIN and normal GOAWAY", async () => {
    const { session, peer } = await openSession();
    session.close();
    await peer.closed;
    expect(peer.goAway).toBe(GoAwayCode.NormalTermination);
    expect(peer.controlFin).toBe(true);
    expect(peer.pings).toBe(1);
  });

  it("acknowledges a clean control FIN with a normal GOAWAY", async () => {
    const { peer } = await openSession();
    peer.node.control?.end();
    await peer.closed;
    expect(peer.goAway).toBe(GoAwayCode.NormalTermination);
  });

  it.each(["reset", "truncated header"] as const)(
    "aborts on a broken control stream (%s)",
    async (cause) => {
      const { peer } = await openSession();
      if (cause === "reset") peer.node.control?.reset();
      else {
        peer.node.control?.send(Uint8Array.of(0, 0));
        peer.node.control?.end();
      }
      await peer.closed;
      expect(peer.goAway).toBe(GoAwayCode.InternalError);
    },
  );

  it("aborts a pending renewal when the client closes", async () => {
    const { session, peer } = await openSession();
    const renewal = session.reauth("ticket");
    session.close("cancelled");
    await expect(renewal).rejects.toThrow("cancelled");
    await peer.closed;
    expect(peer.goAway).toBe(GoAwayCode.InternalError);
  });

  it("resets an outstanding request when closing a busy session", async () => {
    const { session, peer } = await openSession();
    const opening = session.openStream("svc:fs");
    await expect
      .poll(() => {
        return peer.node.opens;
      })
      .toHaveLength(1);
    session.close("cancelled");
    await expect(opening).rejects.toThrow("cancelled");
    await peer.closed;
    expect(peer.node.resets).toHaveLength(1);
  });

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
    const { session, peer } = await openSession();

    const stream = session.openStream("svc:fs");
    await expect
      .poll(() => {
        return peer.node.opens;
      })
      .toHaveLength(1);
    peer.close(1000, "shutdown");

    await expect(stream).rejects.toThrow("shutdown");
    await expect(session.closed).resolves.toBe("shutdown");
  });
});
