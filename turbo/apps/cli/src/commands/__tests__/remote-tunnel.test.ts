import { createConnection, createServer, type AddressInfo } from "node:net";
import {
  FRAME,
  decodeFrame,
  decodeJson,
  encodeFrame,
  encodeJson,
} from "@okouai/core/node-tunnel/frames";
import { http, HttpResponse, ws } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WebSocketServer } from "ws";
import { server } from "../../mocks/server";
import { createRemoteCommand } from "../remote";

const DIRECTORY_URL = "http://localhost:3000/api/run/remote-devices/directory";
const TICKETS_URL = "http://localhost:3000/api/node-tunnel/tickets";
const CHAT_THREAD_ID = "a0000000-0000-4000-8000-000000000001";
const DEVICE_ID = "b0000000-0000-4000-8000-000000000001";
const CONNECTION_ID = "00000000-0000-4000-8000-000000000123";
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";

function createSandboxToken(capabilities: readonly string[]): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const payload = Buffer.from(
    JSON.stringify({ scope: "okou", capabilities }),
  ).toString("base64url");
  return `vm0_sandbox_${header}.${payload}.signature`;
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

/**
 * Minimal loopback node: answers hello with welcome and bridges each
 * `tcp://127.0.0.1:<port>` stream to a local TCP socket.
 */
function startFakeNode(opens: unknown[]) {
  const wss = new WebSocketServer({
    host: "127.0.0.1",
    port: 0,
    path: "/v1/tunnel",
  });
  wss.on("connection", (socket) => {
    const tcp = new Map<number, ReturnType<typeof createConnection>>();
    const send = (frame: Uint8Array) => {
      socket.send(frame);
    };
    socket.on("message", (data: Buffer) => {
      const frame = decodeFrame(new Uint8Array(data));
      if (!frame) return;
      if (frame.type === FRAME.CONTROL) {
        send(
          encodeFrame(
            FRAME.CONTROL,
            0,
            encodeJson({
              type: "welcome",
              version: 1,
              nodeId: NODE_ID,
              kind: "desktop",
              nodeVersion: "1.8.0",
              services: ["tcp"],
              limits: {
                maxStreams: 128,
                maxFramePayload: 65_536,
                streamWindow: 4_194_304,
                connectionWindow: 4_194_304,
              },
              sessionId: "session",
              ticketExp: Math.floor(Date.now() / 1000) + 300,
            }),
          ),
        );
        return;
      }
      if (frame.type === FRAME.OPEN) {
        const open = decodeJson(frame.payload) as { target: string };
        const { target } = open;
        opens.push(open);
        const port = Number(target.split(":").pop());
        const connection = createConnection(port, "127.0.0.1", () => {
          send(encodeFrame(FRAME.OPEN_OK, frame.streamId));
        });
        connection.on("data", (chunk: Buffer) => {
          send(encodeFrame(FRAME.DATA, frame.streamId, new Uint8Array(chunk)));
        });
        connection.on("end", () => {
          send(encodeFrame(FRAME.END, frame.streamId));
        });
        tcp.set(frame.streamId, connection);
        return;
      }
      if (frame.type === FRAME.DATA)
        tcp.get(frame.streamId)?.write(frame.payload);
      if (frame.type === FRAME.END) tcp.get(frame.streamId)?.end();
    });
  });
  return wss;
}

const errorSpy = vi.spyOn(console, "error").mockImplementation(() => {});
const exitSpy = vi.spyOn(process, "exit").mockImplementation(() => {
  throw new Error("process.exit called");
});

beforeEach(() => {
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
                id: CONNECTION_ID,
                displayName: "Test Mac Desktop",
                lastSeenAt: null,
                sshDependencyIds: [],
              },
            ],
          },
        ],
      });
    }),
  );
  vi.stubEnv("OKOU_TOKEN", createSandboxToken(["computer-use:shell:write"]));
  vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
  errorSpy.mockClear();
  exitSpy.mockClear();
});

afterEach(() => {
  vi.unstubAllEnvs();
});

describe("okou remote pipe over the node tunnel", () => {
  it("forwards TCP through a tcp:// tunnel stream on the local node", async () => {
    const echo = createServer((socket) => {
      socket.on("data", (chunk: Buffer) => {
        socket.end(chunk);
      });
    });
    await new Promise<void>((resolve) => {
      echo.listen(0, "127.0.0.1", resolve);
    });
    const remotePort = (echo.address() as AddressInfo).port;
    const opens: unknown[] = [];
    const node = startFakeNode(opens);
    await new Promise<void>((resolve) => {
      node.once("listening", resolve);
    });
    const nodePort = (node.address() as AddressInfo).port;
    const ticketRequests: unknown[] = [];
    server.use(
      ws
        .link(`ws://127.0.0.1:${nodePort}/*`)
        .addEventListener("connection", ({ server: node }) => {
          node.connect();
        }),
      http.post(TICKETS_URL, async ({ request }) => {
        ticketRequests.push(await request.json());
        return HttpResponse.json({
          ticket: "ticket",
          ticketExp: Math.floor(Date.now() / 1000) + 300,
          nodeId: NODE_ID,
          localPort: nodePort,
          threadId: "thread-1",
          threadTitle: "检查日志",
        });
      }),
    );

    // Pick the local port last: a port freed earlier could go to the fake
    // node's own listener, and the command would then fail with EADDRINUSE.
    const localPort = await allocateFreePort();
    const command = createRemoteCommand().parseAsync([
      "node",
      "okou",
      "pipe",
      String(localPort),
      "--remote-port",
      String(remotePort),
      "--connection-id",
      CONNECTION_ID,
      "--reason",
      "Forward local echo server",
    ]);
    await vi.waitFor(() => {
      expect(errorSpy.mock.calls.flat().join("\n")).toContain(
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
      socket.end("hello through the node tunnel");
    });
    expect(echoed).toBe("hello through the node tunnel");
    expect(ticketRequests).toStrictEqual([
      { connectionId: CONNECTION_ID, services: ["tcp"] },
    ]);
    // OPEN carries the labels the node writes to the Desktop activity log.
    expect(opens).toStrictEqual([
      {
        target: `tcp://127.0.0.1:${remotePort}`,
        reason: "Forward local echo server",
        threadId: "thread-1",
        threadTitle: "检查日志",
      },
    ]);

    for (const client of node.clients) client.close(1000, "node stopped");
    await command;
    expect(errorSpy.mock.calls.flat().join("\n")).toContain("pipe closed:");
    node.close();
    echo.close();
  });

  it.each([
    {
      status: 403,
      code: "REMOTE_DEVICE_ACCESS_REQUIRED",
      message: "Remote Device access is required for this computer",
    },
    { status: 409, code: "HOST_OFFLINE", message: "Computer is offline" },
  ])(
    "prints the API's $code refusal and exits 1",
    async ({ status, code, message }) => {
      server.use(
        http.post(TICKETS_URL, () => {
          return HttpResponse.json({ error: { code, message } }, { status });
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
          CONNECTION_ID,
          "--reason",
          "Forward port",
        ]),
      ).rejects.toThrow("process.exit called");

      expect(errorSpy.mock.calls.flat().join("\n")).toContain(message);
      expect(exitSpy).toHaveBeenCalledWith(1);
      // Nothing listens on the local port after the refusal.
      await expect(
        new Promise<void>((resolve, reject) => {
          const probe = createServer();
          probe.once("error", reject);
          probe.listen(localPort, "127.0.0.1", () => {
            probe.close(() => {
              resolve();
            });
          });
        }),
      ).resolves.toBeUndefined();
    },
  );
});
