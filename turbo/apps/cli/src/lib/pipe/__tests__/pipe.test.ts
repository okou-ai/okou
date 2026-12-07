import { execFile } from "node:child_process";
import { chmod, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import {
  createConnection,
  createServer,
  type AddressInfo,
  type Socket,
} from "node:net";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { PassThrough } from "node:stream";
import { promisify } from "node:util";
import { ws } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WebSocketServer, type WebSocket as RelaySocket } from "ws";
import { server } from "../../../mocks/server";
import { buildHostLaunchCommand } from "../../../commands/pipe/wake";
import {
  connectPipe,
  createPipeUrl,
  runRemoteExec,
  serveForward,
} from "../client";
import type { PipeConnection, PipeConnectionOptions } from "../connection";
import { runPipeHost } from "../host";

const execFileAsync = promisify(execFile);

type Role = "client" | "host";

interface Relay {
  readonly url: string;
  /** Abruptly cuts a role's connection, as a network drop would. */
  readonly drop: (role: Role) => void;
  /** Stops answering and forwarding for a role, like a link that died silently. */
  readonly freeze: (role: Role) => void;
  /**
   * Stops forwarding a role's frames while still answering its pings, like a
   * peer that vanished behind a proxy that keeps its connection open.
   */
  readonly mute: (role: Role) => void;
  /** Binary frames forwarded from a role so far. */
  readonly framesFrom: (role: Role) => number;
  readonly close: () => Promise<void>;
}

const PAIRED = JSON.stringify({ type: "paired" });

// Test double for the pipe Worker with the same semantics: one current socket
// per role (a reconnect replaces the old one), "paired" on every (re)pairing,
// frames without a peer are dropped, "ping" is answered with "pong", every
// socket close is a drop, and only a peer's close message ends the pipe.
function startRelay(): Promise<Relay> {
  const relayServer = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  const pipes = new Map<string, Map<Role, RelaySocket>>();
  const frozen = new Set<RelaySocket>();
  const muted = new Set<Role>();
  const forwarded = new Map<Role, number>();
  relayServer.on("connection", (socket, request) => {
    const url = new URL(request.url ?? "/", "http://relay");
    const role: Role =
      url.searchParams.get("role") === "host" ? "host" : "client";
    const peers = pipes.get(url.pathname) ?? new Map<Role, RelaySocket>();
    pipes.set(url.pathname, peers);
    peers.get(role)?.close(4409, "Replaced by a newer connection");
    peers.set(role, socket);
    const peerOf = () => {
      return peers.get(role === "client" ? "host" : "client");
    };
    const peer = peerOf();
    if (peer) {
      socket.send(PAIRED);
      peer.send(PAIRED);
    }
    socket.on("message", (data, isBinary) => {
      if (frozen.has(socket) || peers.get(role) !== socket) return;
      if (!isBinary) {
        const text = String(data);
        if (text === "ping") socket.send("pong");
        const request: unknown = text === "ping" ? null : JSON.parse(text);
        if (
          typeof request === "object" &&
          request !== null &&
          "type" in request &&
          request.type === "close"
        ) {
          const reason = "reason" in request ? String(request.reason) : "";
          for (const other of peers.values()) {
            other.send(JSON.stringify({ type: "closed", reason }));
            other.close(1000, reason);
          }
          pipes.delete(url.pathname);
        }
        return;
      }
      const target = peerOf();
      if (target && !frozen.has(target) && !muted.has(role)) {
        forwarded.set(role, (forwarded.get(role) ?? 0) + 1);
        target.send(data, { binary: isBinary });
      }
    });
    socket.on("close", () => {
      if (peers.get(role) === socket) peers.delete(role);
    });
  });
  return new Promise((resolve) => {
    relayServer.on("listening", () => {
      const { port } = relayServer.address() as AddressInfo;
      resolve({
        url: `ws://127.0.0.1:${port}`,
        drop: (role) => {
          for (const peers of pipes.values()) peers.get(role)?.terminate();
        },
        freeze: (role) => {
          for (const peers of pipes.values()) {
            const socket = peers.get(role);
            if (socket) frozen.add(socket);
          }
        },
        mute: (role) => {
          muted.add(role);
        },
        framesFrom: (role) => {
          return forwarded.get(role) ?? 0;
        },
        close: () => {
          return new Promise<void>((done) => {
            for (const client of relayServer.clients) client.terminate();
            relayServer.close(() => {
              done();
            });
          });
        },
      });
    });
  });
}

let relay: Relay;
let connection: PipeConnection | null = null;
let directory: string;
const hostLog: string[] = [];

beforeEach(async () => {
  relay = await startRelay();
  // Pipes talk to the real relay double rather than an MSW mock.
  server.use(
    ws.link(`${relay.url}/*`).addEventListener("connection", ({ server }) => {
      return server.connect();
    }),
  );
  directory = await mkdtemp(join(tmpdir(), "okou-pipe-"));
  hostLog.length = 0;
});

afterEach(async () => {
  connection?.close();
  connection = null;
  await relay.close();
  await rm(directory, { recursive: true, force: true });
});

async function connectToInProcessHost(
  options: PipeConnectionOptions = {},
): Promise<PipeConnection> {
  connection = await connectPipe(
    async (pipeUrl) => {
      const { log: _clientLog, ...hostOptions } = options;
      runPipeHost(
        pipeUrl,
        (message) => {
          hostLog.push(message);
        },
        hostOptions,
      ).then(
        (reason) => {
          hostLog.push(`host closed: ${reason}`);
        },
        (error: unknown) => {
          hostLog.push(`host failed: ${String(error)}`);
        },
      );
    },
    { ...options, pipeUrl: createPipeUrl(relay.url) },
  );
  return connection;
}

async function listen(
  handler: (socket: Socket) => void,
): Promise<{ readonly port: number; readonly close: () => void }> {
  const target = createServer({ allowHalfOpen: true }, handler);
  await new Promise<void>((resolve) => {
    target.listen(0, "127.0.0.1", resolve);
  });
  return {
    port: (target.address() as AddressInfo).port,
    close: () => {
      target.close();
    },
  };
}

/** Echo server; `onEchoed` observes the running total of echoed bytes. */
async function echoServer(
  onEchoed: (total: number) => void = () => {},
): Promise<{
  readonly port: number;
  readonly close: () => void;
}> {
  let total = 0;
  return listen((socket) => {
    socket.on("data", (chunk: Buffer) => {
      socket.write(chunk);
      total += chunk.length;
      onEchoed(total);
    });
    socket.on("end", () => {
      socket.end();
    });
  });
}

function patterned(size: number, seed = 0): Buffer {
  const payload = Buffer.alloc(size);
  for (let index = 0; index < payload.length; index++) {
    payload[index] = (index + seed) % 251;
  }
  return payload;
}

/** Sends `payload` through a forwarded port and collects as many bytes back. */
function exchange(port: number, payload: Buffer): Promise<Buffer> {
  return new Promise<Buffer>((resolve, reject) => {
    const socket = createConnection(port, "127.0.0.1");
    const chunks: Buffer[] = [];
    let size = 0;
    socket.on("data", (chunk: Buffer) => {
      chunks.push(chunk);
      size += chunk.length;
      if (size >= payload.length) {
        socket.end();
        resolve(Buffer.concat(chunks));
      }
    });
    socket.on("error", reject);
    socket.write(payload);
  });
}

function collect(stream: PassThrough): () => Buffer {
  const chunks: Buffer[] = [];
  stream.on("data", (chunk: Buffer) => {
    chunks.push(chunk);
  });
  return () => {
    return Buffer.concat(chunks);
  };
}

describe("okou pipe", () => {
  it("forwards a sandbox port to the host's loopback, larger than the windows", async () => {
    // Echo server standing in for a development server on the computer.
    const echo = await echoServer();
    const pipe = await connectToInProcessHost();
    const forward = await serveForward(pipe, 0, echo.port, () => {});
    const localPort = (forward.address() as AddressInfo).port;

    // 10 MiB exceeds the 4 MiB stream and connection windows, so WINDOW
    // updates and ACKs must flow.
    const payload = patterned(10 * 1024 * 1024);
    const received = await exchange(localPort, payload);

    expect(received.equals(payload)).toBe(true);
    forward.close();
    echo.close();
  });

  it("keeps streams intact while either side's relay connection drops", async () => {
    // Cut a connection each time another 6 MiB has made it through.
    const drops: Role[] = ["client", "host", "client", "host"];
    let dropped = 0;
    const echo = await echoServer((total) => {
      const role = drops[dropped];
      if (role && total >= (dropped + 1) * 6 * 1024 * 1024) {
        relay.drop(role);
        dropped += 1;
      }
    });
    const pipe = await connectToInProcessHost();
    const forward = await serveForward(pipe, 0, echo.port, () => {});
    const localPort = (forward.address() as AddressInfo).port;

    const payload = patterned(32 * 1024 * 1024);
    const received = await exchange(localPort, payload);

    expect(dropped).toBe(drops.length);
    expect(received.equals(payload)).toBe(true);
    expect(hostLog).toContain("pipe resumed");
    forward.close();
    echo.close();
  });

  it("replaces a relay connection that stops responding", async () => {
    const echo = await echoServer();
    const messages: string[] = [];
    const pipe = await connectToInProcessHost({
      heartbeatIntervalMs: 50,
      relaySilenceTimeoutMs: 300,
      log: (message) => {
        messages.push(message);
      },
    });
    const forward = await serveForward(pipe, 0, echo.port, () => {});
    const localPort = (forward.address() as AddressInfo).port;

    relay.freeze("client");
    const payload = patterned(1024 * 1024, 7);
    const received = await exchange(localPort, payload);

    expect(received.equals(payload)).toBe(true);
    expect(messages).toContain("relay stopped responding; reconnecting");
  });

  it("closes the pipe when the relay stays unreachable", async () => {
    const messages: string[] = [];
    const pipe = await connectToInProcessHost({
      reconnectTimeoutMs: 500,
      log: (message) => {
        messages.push(message);
      },
    });

    await relay.close();

    await expect(pipe.waitForClose()).resolves.toMatch(
      /^Lost the pipe relay connection/,
    );
    expect(
      messages.some((message) => {
        return message.endsWith("reconnecting");
      }),
    ).toBe(true);
  });

  it("keeps an idle pipe alive by acknowledging on every heartbeat", async () => {
    const pipe = await connectToInProcessHost({
      heartbeatIntervalMs: 20,
      peerSilenceTimeoutMs: 100,
    });
    const heard = relay.framesFrom("host");

    // Ten heartbeats span twice the silence timeout without any stream.
    await vi.waitFor(() => {
      expect(relay.framesFrom("host")).toBeGreaterThan(heard + 10);
    });

    expect(pipe.closed).toBe(false);
  });

  it("ends the pipe when the other end stops responding behind a live relay", async () => {
    const pipe = await connectToInProcessHost({
      heartbeatIntervalMs: 20,
      peerSilenceTimeoutMs: 200,
    });

    relay.mute("host");

    await expect(pipe.waitForClose()).resolves.toBe(
      "The other end of the pipe stopped responding",
    );
    await vi.waitFor(() => {
      expect(hostLog).toContain(
        "host closed: The other end of the pipe stopped responding",
      );
    });
  });

  it("carries more concurrent connections than the old 16-stream limit", async () => {
    const echo = await echoServer();
    const pipe = await connectToInProcessHost();
    const forward = await serveForward(pipe, 0, echo.port, () => {});
    const localPort = (forward.address() as AddressInfo).port;

    const payloads = Array.from({ length: 40 }, (_, index) => {
      return patterned(256 * 1024, index);
    });
    const received = await Promise.all(
      payloads.map((payload) => {
        return exchange(localPort, payload);
      }),
    );

    expect(
      received.every((bytes, index) => {
        return bytes.equals(payloads[index] ?? Buffer.alloc(0));
      }),
    ).toBe(true);
    forward.close();
    echo.close();
  });

  it("keeps the response flowing after the local client half-closes", async () => {
    // Replies only after the request side ends, like `nc -N` style clients.
    const responder = await listen((socket) => {
      let size = 0;
      socket.on("data", (chunk: Buffer) => {
        size += chunk.length;
      });
      socket.on("end", () => {
        socket.end(`received ${size} bytes`);
      });
    });
    const pipe = await connectToInProcessHost();
    const forward = await serveForward(pipe, 0, responder.port, () => {});
    const localPort = (forward.address() as AddressInfo).port;

    const reply = await new Promise<string>((resolve, reject) => {
      const socket = createConnection(localPort, "127.0.0.1");
      const chunks: Buffer[] = [];
      socket.on("data", (chunk: Buffer) => {
        chunks.push(chunk);
      });
      socket.on("end", () => {
        resolve(Buffer.concat(chunks).toString());
      });
      socket.on("error", reject);
      socket.end(patterned(100_000));
    });

    expect(reply).toBe("received 100000 bytes");
    forward.close();
    responder.close();
  });

  it("runs rsync's server side with stdio, stderr and exit status", async () => {
    // A stand-in `rsync` that echoes its arguments and input, then fails.
    const rsync = join(directory, "rsync");
    await writeFile(
      rsync,
      `#!/bin/sh\necho "args:$*"\ncat\necho "warning" >&2\nexit 3\n`,
    );
    await chmod(rsync, 0o755);
    const pipe = await connectToInProcessHost();
    const stdin = new PassThrough();
    const stdout = new PassThrough();
    const stderr = new PassThrough();
    const output = collect(stdout);
    const errors = collect(stderr);

    const exit = runRemoteExec(pipe, [rsync, "--server", "-a", "~/dest"], {
      stdin,
      stdout,
      stderr,
    });
    stdin.end("payload");

    await expect(exit).resolves.toBe(3);
    const home = process.env.HOME ?? "";
    expect(output().toString()).toBe(
      `args:--server -a ${join(home, "dest")}\npayload`,
    );
    expect(errors().toString()).toBe("warning\n");
  });

  it("ends the host when the client closes the pipe", async () => {
    const pipe = await connectToInProcessHost();

    pipe.close("Done");

    await expect
      .poll(() => {
        return hostLog.at(-1);
      })
      .toBe("host closed: Done");
  });

  it("refuses commands other than rsync's server side", async () => {
    const pipe = await connectToInProcessHost();
    const stdio = {
      stdin: new PassThrough(),
      stdout: new PassThrough(),
      stderr: new PassThrough(),
    };

    await expect(
      runRemoteExec(pipe, ["sh", "-c", "echo pwned"], stdio),
    ).rejects.toThrow("This computer only runs `rsync --server`");
    await expect(
      runRemoteExec(pipe, ["rsync", "--daemon"], stdio),
    ).rejects.toThrow("This computer only runs `rsync --server`");
  });

  it("reports an unreachable loopback port when a forwarded connection opens", async () => {
    const closed = createServer();
    await new Promise<void>((resolve) => {
      closed.listen(0, "127.0.0.1", resolve);
    });
    const unusedPort = (closed.address() as AddressInfo).port;
    await new Promise<void>((resolve) => {
      closed.close(() => {
        resolve();
      });
    });
    const pipe = await connectToInProcessHost();

    await expect(
      pipe.openStream({ v: 1, service: "tcp", port: unusedPort }),
    ).rejects.toThrow(`Could not connect to localhost:${unusedPort}`);
  });
});

describe("pipe host launch command", () => {
  it("writes the host script and starts it detached with the pipe URL", async () => {
    // Stand-in host script: records its arguments where the test can read them.
    const marker = join(directory, "started.txt");
    const script = `import { writeFileSync } from "node:fs";\nwriteFileSync(${JSON.stringify(marker)}, process.argv[2]);\n`;
    const pipeUrl = createPipeUrl("wss://pipe.okou.site");
    const command = buildHostLaunchCommand(script, pipeUrl);

    const { stdout } = await execFileAsync("sh", ["-c", command], {
      env: {
        HOME: directory,
        PATH: `${dirname(process.execPath)}:/usr/bin:/bin`,
      },
    });

    expect(stdout).toContain("okou-pipe-host-ready-42");
    await expect
      .poll(async () => {
        return readFile(marker, "utf8").catch(() => {
          return "";
        });
      })
      .toBe(pipeUrl);
  });

  it("rejects URLs that would need shell quoting", () => {
    expect(() => {
      return buildHostLaunchCommand("", "wss://pipe.okou.site/v1/pipes/'x'");
    }).toThrow("Unexpected pipe URL");
  });
});
