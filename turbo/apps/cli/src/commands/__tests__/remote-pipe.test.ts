import { randomBytes } from "node:crypto";
import { createConnection, createServer, type AddressInfo } from "node:net";
import { Command } from "commander";
import { http, HttpResponse, ws } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WebSocketServer, type WebSocket as RelaySocket } from "ws";
import { server } from "../../mocks/server";
import { registerCommands } from "../../okou";
import { runPipeHost } from "../../lib/pipe/host";
import { createRemoteCommand } from "../remote";

const API_BASE = "http://localhost:3000/api/computer-use";
const DIRECTORY_URL = "http://localhost:3000/api/run/remote-devices/directory";
const CHAT_THREAD_ID = "a0000000-0000-4000-8000-000000000001";
const DEVICE_ID = "b0000000-0000-4000-8000-000000000001";
const DESKTOP_CONNECTION_ID = "00000000-0000-4000-8000-000000000123";
const TEST_PIPE_SUB = "org_test:user_test";
const TEST_PIPE_CLIENT_SIG = "C".repeat(43);
const TEST_PIPE_HOST_SIG = "H".repeat(43);
const TEST_PIPE_EXP = Math.floor(Date.now() / 1000) + 60 * 60;

function buildHostPipeUrl(pipeId: string, port: number): string {
  const url = new URL(`/v1/pipes/${pipeId}`, relay.url);
  url.searchParams.set("role", "host");
  url.searchParams.set("sub", TEST_PIPE_SUB);
  url.searchParams.set("port", String(port));
  url.searchParams.set("exp", String(TEST_PIPE_EXP));
  url.searchParams.set("sig", TEST_PIPE_HOST_SIG);
  return url.toString();
}

function createSandboxToken(capabilities: readonly string[]): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const payload = Buffer.from(
    JSON.stringify({ scope: "okou", capabilities }),
  ).toString("base64url");
  return `vm0_sandbox_${header}.${payload}.signature`;
}

function startLocalRelay(): Promise<{
  readonly url: string;
  readonly connections: () => number;
  readonly close: () => Promise<void>;
}> {
  const relayServer = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  const pipes = new Map<string, Map<"client" | "host", RelaySocket>>();
  let connections = 0;
  relayServer.on("connection", (socket, request) => {
    connections += 1;
    const url = new URL(request.url ?? "/", "http://relay");
    const role: "client" | "host" =
      url.searchParams.get("role") === "host" ? "host" : "client";
    const expectedSig =
      role === "host" ? TEST_PIPE_HOST_SIG : TEST_PIPE_CLIENT_SIG;
    const port = Number(url.searchParams.get("port"));
    if (
      url.searchParams.get("sub") !== TEST_PIPE_SUB ||
      url.searchParams.get("exp") !== String(TEST_PIPE_EXP) ||
      url.searchParams.get("sig") !== expectedSig ||
      !Number.isInteger(port) ||
      port < 1 ||
      port > 65535
    ) {
      socket.close(1008, "Unauthorized");
      return;
    }
    const peers =
      pipes.get(url.pathname) ?? new Map<"client" | "host", RelaySocket>();
    pipes.set(url.pathname, peers);
    peers.get(role)?.close(4409, "Replaced by a newer connection");
    peers.set(role, socket);
    const peerOf = () => {
      return peers.get(role === "client" ? "host" : "client");
    };
    const peer = peerOf();
    if (peer) {
      const paired = JSON.stringify({ type: "paired" });
      socket.send(paired);
      peer.send(paired);
    }
    socket.on("message", (data, isBinary) => {
      if (peers.get(role) !== socket) return;
      if (!isBinary) {
        const text = String(data);
        if (text === "ping") {
          socket.send("pong");
          return;
        }
        const parsed: unknown = JSON.parse(text);
        if (
          typeof parsed === "object" &&
          parsed !== null &&
          "type" in parsed &&
          parsed.type === "close"
        ) {
          const reason = "reason" in parsed ? String(parsed.reason) : "";
          for (const other of peers.values()) {
            other.send(JSON.stringify({ type: "closed", reason }));
            other.close(1000, reason);
          }
          pipes.delete(url.pathname);
        }
        return;
      }
      peerOf()?.send(data, { binary: true });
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
        connections: () => {
          return connections;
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

async function allocateFreePort(): Promise<number> {
  const probe = createServer();
  await new Promise<void>((resolve) => {
    probe.listen(0, "127.0.0.1", resolve);
  });
  const { port } = probe.address() as AddressInfo;
  await new Promise<void>((resolve) => {
    probe.close(() => {
      resolve();
    });
  });
  return port;
}

const errorSpy = vi.spyOn(console, "error").mockImplementation(() => {});
const exitSpy = vi.spyOn(process, "exit").mockImplementation(() => {
  throw new Error("process.exit called");
});

let relay: Awaited<ReturnType<typeof startLocalRelay>>;

beforeEach(async () => {
  relay = await startLocalRelay();
  server.use(
    http.get(DIRECTORY_URL, () => {
      return HttpResponse.json({
        chatThreadId: CHAT_THREAD_ID,
        devices: [
          {
            id: DEVICE_ID,
            displayName: "Test Mac",
            accessAllowed: true,
            accessExpiresAt: null,
            connections: [
              {
                kind: "desktop",
                id: DESKTOP_CONNECTION_ID,
                displayName: "Test Mac Desktop",
                lastSeenAt: null,
                sshDependencyIds: [],
              },
            ],
          },
        ],
      });
    }),
    http.post(`${API_BASE}/shell/pipes`, async ({ request }) => {
      const body = (await request.json()) as {
        port?: number;
        hostId?: string;
      };
      return HttpResponse.json({
        pipeId: randomBytes(32).toString("base64url"),
        sub: TEST_PIPE_SUB,
        port: body.port ?? 3000,
        exp: TEST_PIPE_EXP,
        clientSig: TEST_PIPE_CLIENT_SIG,
        wakeMode: "direct",
        relayUrl: relay.url,
      });
    }),
    ws.link(`${relay.url}/*`).addEventListener("connection", ({ server }) => {
      return server.connect();
    }),
  );
  vi.stubEnv("OKOU_TOKEN", createSandboxToken(["computer-use:shell:write"]));
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  vi.stubEnv("OKOU_PIPE_RELAY_URL", relay.url);
  errorSpy.mockClear();
  exitSpy.mockClear();
});

afterEach(async () => {
  vi.unstubAllEnvs();
  await relay.close();
});

describe("okou remote pipe command", () => {
  it("shows remote in okou help only when the run token grants a remote capability", () => {
    const allowedCli = new Command();
    registerCommands(allowedCli);
    expect(allowedCli.helpInformation()).toMatch(/\bremote\b/);

    vi.stubEnv("OKOU_TOKEN", createSandboxToken(["computer-use:write"]));
    const deniedCli = new Command();
    registerCommands(deniedCli);
    expect(deniedCli.helpInformation()).not.toMatch(/\bremote\b/);
  });

  it("rejects invalid ports at argument parsing", async () => {
    const parse = async (args: string[]) => {
      const command = createRemoteCommand();
      command.exitOverride();
      command.configureOutput({ writeErr: () => {} });
      for (const sub of command.commands) {
        sub.exitOverride();
        sub.configureOutput({ writeErr: () => {} });
      }
      await command.parseAsync(["node", "okou", ...args]);
    };

    await expect(
      parse([
        "pipe",
        "0",
        "--connection-id",
        DESKTOP_CONNECTION_ID,
        "--reason",
        "Forward port",
      ]),
    ).rejects.toThrow("Expected a TCP port from 1 to 65535");
    await expect(
      parse([
        "pipe",
        "65536",
        "--connection-id",
        DESKTOP_CONNECTION_ID,
        "--reason",
        "Forward port",
      ]),
    ).rejects.toThrow("Expected a TCP port from 1 to 65535");
    await expect(
      parse([
        "pipe",
        "3000",
        "--remote-port",
        "not-a-port",
        "--connection-id",
        DESKTOP_CONNECTION_ID,
        "--reason",
        "Forward port",
      ]),
    ).rejects.toThrow("Expected a TCP port from 1 to 65535");
  });

  it("wakes the host via direct pipe wake, forwards TCP, and cleans up signal listeners", async () => {
    const echo = createServer((socket) => {
      socket.on("data", (chunk: Buffer) => {
        socket.end(chunk);
      });
    });
    await new Promise<void>((resolve) => {
      echo.listen(0, "127.0.0.1", resolve);
    });
    const remotePort = (echo.address() as AddressInfo).port;
    const localPort = await allocateFreePort();

    const grantRequests: Array<Record<string, unknown>> = [];
    const hostState: {
      done?: Promise<string>;
      pipeUrl?: string;
    } = {};

    server.use(
      http.post(`${API_BASE}/shell/pipes`, async ({ request }) => {
        const body = (await request.json()) as {
          port?: number;
          hostId?: string;
          mode?: string;
        };
        grantRequests.push(body);
        const pipeId = randomBytes(32).toString("base64url");
        const port = body.port ?? 3000;
        const hostUrl = buildHostPipeUrl(pipeId, port);
        hostState.pipeUrl = hostUrl;
        hostState.done = runPipeHost(hostUrl, () => {});
        return HttpResponse.json({
          pipeId,
          sub: TEST_PIPE_SUB,
          port,
          exp: TEST_PIPE_EXP,
          clientSig: TEST_PIPE_CLIENT_SIG,
          wakeMode: "direct",
          relayUrl: relay.url,
        });
      }),
    );

    const sigintBefore = process.listenerCount("SIGINT");
    const sigtermBefore = process.listenerCount("SIGTERM");

    const commandPromise = createRemoteCommand().parseAsync([
      "node",
      "okou",
      "pipe",
      String(localPort),
      "--remote-port",
      String(remotePort),
      "--connection-id",
      DESKTOP_CONNECTION_ID,
      "--reason",
      "Forward local echo server",
    ]);

    await vi.waitFor(() => {
      const output = errorSpy.mock.calls.flat().join("\n");
      expect(output).toContain(
        `forwarding 127.0.0.1:${localPort} -> computer localhost:${remotePort}`,
      );
    });

    const echoed = await new Promise<string>((resolve, reject) => {
      const socket = createConnection(localPort, "127.0.0.1");
      const chunks: Buffer[] = [];
      socket.on("data", (chunk: Buffer) => {
        chunks.push(chunk);
      });
      socket.on("end", () => {
        resolve(Buffer.concat(chunks).toString("utf8"));
      });
      socket.on("error", reject);
      socket.end("hello through okou remote pipe");
    });

    expect(echoed).toBe("hello through okou remote pipe");
    expect(grantRequests).toHaveLength(1);
    expect(grantRequests[0]).toMatchObject({
      hostId: DESKTOP_CONNECTION_ID,
      port: remotePort,
      mode: "forward",
    });

    expect(hostState.pipeUrl).toBeDefined();
    const terminatorUrl = new URL(hostState.pipeUrl!);
    expect(terminatorUrl.searchParams.get("role")).toBe("host");
    expect(terminatorUrl.searchParams.get("sub")).toBe(TEST_PIPE_SUB);
    expect(terminatorUrl.searchParams.get("port")).toBe(String(remotePort));
    expect(terminatorUrl.searchParams.get("exp")).toBe(String(TEST_PIPE_EXP));
    expect(terminatorUrl.searchParams.get("sig")).toBe(TEST_PIPE_HOST_SIG);
    const terminator = new WebSocket(terminatorUrl);
    terminator.addEventListener("open", () => {
      terminator.send(
        JSON.stringify({ type: "close", reason: "Remote test done" }),
      );
    });
    await commandPromise;
    await hostState.done;

    expect(process.listenerCount("SIGINT")).toBe(sigintBefore);
    expect(process.listenerCount("SIGTERM")).toBe(sigtermBefore);

    echo.close();
  });

  // N2: remove with the 404 fallback in `createNodeTunnelTicket`.
  it("uses the legacy pipe when the API predates the node tunnel routes", async () => {
    const ticketRequests: unknown[] = [];
    const grantRequests: unknown[] = [];
    const hosts: WebSocket[] = [];
    server.use(
      // An API without the route answers its catch-all 404, whose `error` is
      // a string rather than an API error object.
      http.post(
        "http://localhost:3000/api/node-tunnel/tickets",
        async ({ request }) => {
          ticketRequests.push(await request.json());
          return HttpResponse.json({ error: "Not found" }, { status: 404 });
        },
      ),
      http.post(`${API_BASE}/shell/pipes`, async ({ request }) => {
        const body = (await request.json()) as { port: number };
        grantRequests.push(body);
        const pipeId = randomBytes(32).toString("base64url");
        hosts.push(new WebSocket(buildHostPipeUrl(pipeId, body.port)));
        return HttpResponse.json({
          pipeId,
          sub: TEST_PIPE_SUB,
          port: body.port,
          exp: TEST_PIPE_EXP,
          clientSig: TEST_PIPE_CLIENT_SIG,
          wakeMode: "direct",
          relayUrl: relay.url,
        });
      }),
    );
    const localPort = await allocateFreePort();

    const command = createRemoteCommand().parseAsync([
      "node",
      "okou",
      "pipe",
      String(localPort),
      "--connection-id",
      DESKTOP_CONNECTION_ID,
      "--reason",
      "Forward port",
    ]);
    await vi.waitFor(() => {
      expect(errorSpy.mock.calls.flat().join("\n")).toContain(
        `forwarding 127.0.0.1:${localPort} -> computer localhost:${localPort}`,
      );
    });

    expect(ticketRequests).toStrictEqual([
      { connectionId: DESKTOP_CONNECTION_ID, services: ["tcp"] },
    ]);
    expect(grantRequests).toHaveLength(1);
    expect(grantRequests[0]).toMatchObject({
      hostId: DESKTOP_CONNECTION_ID,
      port: localPort,
      mode: "forward",
    });

    for (const host of hosts) {
      host.send(JSON.stringify({ type: "close", reason: "Remote test done" }));
    }
    await command;
  });

  it("aborts pairing immediately when direct wake retry reports revoked access", async () => {
    const wakeRequests: Array<Record<string, unknown>> = [];
    server.use(
      http.post(`${API_BASE}/shell/pipes/wake`, async ({ request }) => {
        wakeRequests.push((await request.json()) as Record<string, unknown>);
        return HttpResponse.json(
          {
            error: {
              message: "Device access revoked",
              code: "FORBIDDEN",
            },
          },
          { status: 403 },
        );
      }),
    );

    const localPort = await allocateFreePort();
    await expect(
      createRemoteCommand().parseAsync([
        "node",
        "okou",
        "pipe",
        String(localPort),
        "--connection-id",
        DESKTOP_CONNECTION_ID,
        "--reason",
        "Forward port",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(wakeRequests).toHaveLength(1);
    expect(wakeRequests[0]).toMatchObject({
      hostId: DESKTOP_CONNECTION_ID,
      port: localPort,
      mode: "forward",
    });
    expect(errorSpy.mock.calls.flat().join("\n")).toContain(
      "Device access revoked",
    );
  });

  it("closes the remote host pipe immediately when the local forward port is already in use", async () => {
    const blocker = createServer();
    await new Promise<void>((resolve) => {
      blocker.listen(0, "127.0.0.1", resolve);
    });
    const busyPort = (blocker.address() as AddressInfo).port;

    let hostReasonPromise: Promise<string> | null = null;
    server.use(
      http.post(`${API_BASE}/shell/pipes`, async ({ request }) => {
        const body = (await request.json()) as {
          port?: number;
          hostId?: string;
        };
        const pipeId = randomBytes(32).toString("base64url");
        const port = body.port ?? busyPort;
        hostReasonPromise = runPipeHost(
          buildHostPipeUrl(pipeId, port),
          () => {},
        );
        return HttpResponse.json({
          pipeId,
          sub: TEST_PIPE_SUB,
          port,
          exp: TEST_PIPE_EXP,
          clientSig: TEST_PIPE_CLIENT_SIG,
          wakeMode: "direct",
          relayUrl: relay.url,
        });
      }),
    );

    try {
      await expect(
        createRemoteCommand().parseAsync([
          "node",
          "okou",
          "pipe",
          String(busyPort),
          "--connection-id",
          DESKTOP_CONNECTION_ID,
          "--reason",
          "Forward busy port",
        ]),
      ).rejects.toThrow("process.exit called");

      expect(hostReasonPromise).not.toBeNull();
      await expect(hostReasonPromise).resolves.toBe(
        "Could not bind local forward port",
      );
    } finally {
      blocker.close();
    }
  });

  it("aborts before opening the relay when pipe grant authorization fails", async () => {
    let wakeCalled = false;
    server.use(
      http.post(`${API_BASE}/shell/pipes`, () => {
        return HttpResponse.json(
          {
            error: {
              message: "Missing required capability: computer-use:shell:write",
              code: "FORBIDDEN",
            },
          },
          { status: 403 },
        );
      }),
      http.post(`${API_BASE}/shell/pipes/wake`, () => {
        wakeCalled = true;
        return HttpResponse.json({ ok: true });
      }),
    );

    const localPort = await allocateFreePort();
    await expect(
      createRemoteCommand().parseAsync([
        "node",
        "okou",
        "pipe",
        String(localPort),
        "--connection-id",
        DESKTOP_CONNECTION_ID,
        "--reason",
        "Forward port",
      ]),
    ).rejects.toThrow("process.exit called");

    expect(relay.connections()).toBe(0);
    expect(wakeCalled).toBe(false);
    expect(errorSpy.mock.calls.flat().join("\n")).toContain(
      "Missing required capability: computer-use:shell:write",
    );
  });
});
