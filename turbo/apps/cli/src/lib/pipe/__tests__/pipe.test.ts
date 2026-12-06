import { execFile } from "node:child_process";
import { chmod, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { createConnection, createServer, type AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { PassThrough } from "node:stream";
import { promisify } from "node:util";
import { ws } from "msw";
import { afterEach, beforeEach, describe, expect, it } from "vitest";
import { WebSocketServer, type WebSocket as RelaySocket } from "ws";
import { server } from "../../../mocks/server";
import { buildHostLaunchCommand } from "../../../commands/pipe/wake";
import {
  connectPipe,
  createPipeUrl,
  runRemoteExec,
  serveForward,
} from "../client";
import type { PipeConnection } from "../connection";
import { runPipeHost } from "../host";

const execFileAsync = promisify(execFile);

// Test double for the pipe Worker: pairs one client and one host per path
// and forwards binary messages verbatim, like the production relay.
function startRelay(): Promise<{ url: string; close: () => Promise<void> }> {
  const server = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  const pipes = new Map<string, Map<string, RelaySocket>>();
  server.on("connection", (socket, request) => {
    const url = new URL(request.url ?? "/", "http://relay");
    const role = url.searchParams.get("role") ?? "";
    const peers = pipes.get(url.pathname) ?? new Map<string, RelaySocket>();
    pipes.set(url.pathname, peers);
    peers.set(role, socket);
    const peerOf = () => {
      return peers.get(role === "client" ? "host" : "client");
    };
    if (peers.size === 2) {
      for (const peer of peers.values()) {
        peer.send(JSON.stringify({ type: "paired" }));
      }
    }
    socket.on("message", (data, isBinary) => {
      peerOf()?.send(data, { binary: isBinary });
    });
    socket.on("close", () => {
      peerOf()?.close(1000, "Peer closed");
    });
  });
  return new Promise((resolve) => {
    server.on("listening", () => {
      const { port } = server.address() as AddressInfo;
      resolve({
        url: `ws://127.0.0.1:${port}`,
        close: () => {
          return new Promise<void>((done) => {
            for (const client of server.clients) client.terminate();
            server.close(() => {
              done();
            });
          });
        },
      });
    });
  });
}

let relay: Awaited<ReturnType<typeof startRelay>>;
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

async function connectToInProcessHost(): Promise<PipeConnection> {
  connection = await connectPipe(async (pipeUrl) => {
    runPipeHost(pipeUrl, (message) => {
      hostLog.push(message);
    }).catch((error: unknown) => {
      hostLog.push(`host failed: ${String(error)}`);
    });
  }, createPipeUrl(relay.url));
  return connection;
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
  it("forwards a sandbox port to the host's loopback, larger than the stream window", async () => {
    // Echo server standing in for a development server on the computer.
    const echo = createServer((socket) => {
      socket.pipe(socket);
    });
    await new Promise<void>((resolve) => {
      echo.listen(0, "127.0.0.1", resolve);
    });
    const remotePort = (echo.address() as AddressInfo).port;
    const pipe = await connectToInProcessHost();
    const forward = await serveForward(pipe, 0, remotePort, () => {});
    const localPort = (forward.address() as AddressInfo).port;

    // 10 MiB exceeds the 4 MiB per-stream window, so WINDOW updates must flow.
    const payload = Buffer.alloc(10 * 1024 * 1024);
    for (let index = 0; index < payload.length; index++) {
      payload[index] = index % 251;
    }
    const received = await new Promise<Buffer>((resolve, reject) => {
      const socket = createConnection(localPort, "127.0.0.1");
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

    expect(received.equals(payload)).toBe(true);
    forward.close();
    echo.close();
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
