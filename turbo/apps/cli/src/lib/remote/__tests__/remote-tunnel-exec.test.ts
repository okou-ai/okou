import { existsSync } from "node:fs";
import { mkdtemp, rm } from "node:fs/promises";
import { createConnection, type AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  encodeExecMessage,
} from "@okouai/core/node-tunnel/exec-codec";
import {
  FRAME,
  decodeFrame,
  encodeFrame,
  encodeJson,
} from "@okouai/core/node-tunnel/frames";
import { http, HttpResponse, ws } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WebSocketServer } from "ws";
import { createRemoteCommand } from "../../../commands/remote";
import { server } from "../../../mocks/server";
import { REMOTE_PIPE_PORT } from "../../pipe/remote-protocol";
import {
  pingDaemon,
  runRemoteDaemonProcess,
  serveRemoteDaemon,
  type RemoteDaemonHandle,
} from "../daemon";
import { runDesktopRemoteExec } from "../exec-client";
import { openCliTunnel, type CliTunnel } from "../tunnel";

const DIRECTORY_URL = "http://localhost:3000/api/run/remote-devices/directory";
const CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const encoder = new TextEncoder();
const decoder = new TextDecoder();

interface ExecCall {
  readonly head: string;
  readonly body: unknown;
}

const REMOTE_STDOUT = "/tmp/okou-remote-host-501/job/stdout";

/** What the node does with the exec request. */
type NodeAnswer = "result" | "rejected" | "reset" | "echo";

function createSandboxToken(capabilities: readonly string[]): string {
  const header = Buffer.from(JSON.stringify({ alg: "HS256" })).toString(
    "base64url",
  );
  const payload = Buffer.from(
    JSON.stringify({ scope: "okou", capabilities }),
  ).toString("base64url");
  return `vm0_sandbox_${header}.${payload}.signature`;
}

/**
 * Loopback node that answers svc:exec with a fixed script result, refuses the
 * request, resets the stream after the command started, or echoes the
 * command's stdin back on stdout. It accepts every `reauth` and records its
 * ticket.
 */
function startExecNode(
  calls: ExecCall[],
  answer: () => NodeAnswer,
  reauths: string[],
) {
  const wss = new WebSocketServer({
    host: "127.0.0.1",
    port: 0,
    path: "/v1/tunnel",
  });
  wss.on("connection", (socket) => {
    const buffers = new Map<number, string>();
    const stdinOf = new Map<
      number,
      { readonly decoder: ExecMessageDecoder; readonly chunks: Uint8Array[] }
    >();
    const send = (type: number, streamId: number, payload?: Uint8Array) => {
      socket.send(encodeFrame(type, streamId, payload));
    };
    socket.on("message", (data: Buffer) => {
      const frame = decodeFrame(new Uint8Array(data));
      if (!frame) return;
      if (frame.type === FRAME.CONTROL) {
        const control = JSON.parse(decoder.decode(frame.payload)) as {
          readonly type: string;
          readonly ticket: string;
        };
        if (control.type === "reauth") {
          reauths.push(control.ticket);
          send(
            FRAME.CONTROL,
            0,
            encodeJson({
              type: "reauthOk",
              ticketExp: Math.floor(Date.now() / 1000) + 300,
            }),
          );
          return;
        }
        send(
          FRAME.CONTROL,
          0,
          encodeJson({
            type: "welcome",
            version: 1,
            nodeId: NODE_ID,
            kind: "gateway",
            nodeVersion: "1.7.0",
            services: ["svc:exec"],
            limits: {
              maxStreams: 128,
              maxFramePayload: 65_536,
              streamWindow: 4_194_304,
              connectionWindow: 4_194_304,
            },
            sessionId: "session",
            ticketExp: Math.floor(Date.now() / 1000) + 300,
          }),
        );
        return;
      }
      if (frame.type === FRAME.OPEN) {
        buffers.set(frame.streamId, "");
        send(FRAME.OPEN_OK, frame.streamId);
        return;
      }
      if (frame.type !== FRAME.DATA) return;
      const stdin = stdinOf.get(frame.streamId);
      if (stdin) {
        // After the upgrade the stream carries the command's stdin.
        for (const message of stdin.decoder.push(frame.payload)) {
          if (message.type === EXEC_MESSAGE.STDIN) {
            stdin.chunks.push(message.payload);
          }
          if (message.type !== EXEC_MESSAGE.STDIN_EOF) continue;
          send(
            FRAME.DATA,
            frame.streamId,
            encodeExecMessage(
              EXEC_MESSAGE.STDOUT,
              Buffer.concat([Buffer.from("from-node:"), ...stdin.chunks]),
            ),
          );
          send(
            FRAME.DATA,
            frame.streamId,
            encodeExecMessage(
              EXEC_MESSAGE.EXIT,
              encodeJson({ code: 0, signal: null, timedOut: false }),
            ),
          );
          send(FRAME.END, frame.streamId);
        }
        return;
      }
      const text =
        (buffers.get(frame.streamId) ?? "") + decoder.decode(frame.payload);
      buffers.set(frame.streamId, text);
      const headEnd = text.indexOf("\r\n\r\n");
      if (headEnd === -1 || calls.length > 0) return;
      const head = text.slice(0, headEnd);
      const length = Number(/Content-Length: (\d+)/i.exec(head)?.[1] ?? 0);
      const body = text.slice(headEnd + 4);
      if (body.length < length) return;
      calls.push({ head, body: JSON.parse(body.slice(0, length)) });
      const upgraded = encoder.encode(
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
      );
      if (answer() === "rejected") {
        const refusal = encoder.encode(
          JSON.stringify({
            error: {
              code: "policy_denied",
              message: "This ticket does not allow svc:exec",
            },
          }),
        );
        send(
          FRAME.DATA,
          frame.streamId,
          encoder.encode(
            `HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: ${refusal.byteLength}\r\n\r\n`,
          ),
        );
        send(FRAME.DATA, frame.streamId, refusal);
        send(FRAME.END, frame.streamId);
        return;
      }
      if (answer() === "echo") {
        stdinOf.set(frame.streamId, {
          decoder: new ExecMessageDecoder(),
          chunks: [],
        });
        send(FRAME.DATA, frame.streamId, upgraded);
        return;
      }
      if (answer() === "reset") {
        send(FRAME.DATA, frame.streamId, upgraded);
        send(
          FRAME.RST,
          frame.streamId,
          encodeJson({ code: "internal", message: "The node is restarting" }),
        );
        return;
      }
      const messages = [
        upgraded,
        encodeExecMessage(
          EXEC_MESSAGE.STARTED,
          encodeJson({
            pid: 4242,
            stdoutPath: REMOTE_STDOUT,
            stderrPath: "/tmp/okou-remote-host-501/job/stderr",
          }),
        ),
        encodeExecMessage(EXEC_MESSAGE.STDOUT, encoder.encode("alpha\n")),
        encodeExecMessage(
          EXEC_MESSAGE.TRUNCATED,
          encodeJson({ stream: "stdout", bytesSent: 6, path: REMOTE_STDOUT }),
        ),
        encodeExecMessage(EXEC_MESSAGE.STDERR, encoder.encode("err-a\n")),
        encodeExecMessage(
          EXEC_MESSAGE.EXIT,
          encodeJson({
            code: 3,
            signal: null,
            timedOut: false,
            stdoutBytes: 9000,
            stderrBytes: 6,
          }),
        ),
      ];
      for (const message of messages) send(FRAME.DATA, frame.streamId, message);
      send(FRAME.END, frame.streamId);
    });
  });
  return wss;
}

describe("okou remote exec over the node tunnel", () => {
  let workDir: string;
  let node: WebSocketServer;
  let tunnel: CliTunnel | null = null;
  let daemon: RemoteDaemonHandle | null = null;
  const calls: ExecCall[] = [];
  const reauths: string[] = [];
  let answer: NodeAnswer = "result";

  beforeEach(async () => {
    calls.length = 0;
    reauths.length = 0;
    answer = "result";
    workDir = await mkdtemp(join(tmpdir(), "okou-tunnel-"));
    vi.stubEnv("TMPDIR", workDir);
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    node = startExecNode(
      calls,
      () => {
        return answer;
      },
      reauths,
    );
    await new Promise<void>((resolve) => {
      node.once("listening", resolve);
    });
    const nodePort = (node.address() as AddressInfo).port;
    server.use(
      ws
        .link(`ws://127.0.0.1:${nodePort}/*`)
        .addEventListener("connection", ({ server: target }) => {
          target.connect();
        }),
      http.post("http://localhost:3000/api/node-tunnel/tickets", () => {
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
  });

  afterEach(async () => {
    await daemon?.close();
    daemon = null;
    tunnel?.close("test cleanup");
    tunnel = null;
    node.close();
    vi.unstubAllEnvs();
    vi.restoreAllMocks();
    await rm(workDir, { recursive: true, force: true });
  });

  it("runs the command as svc:exec and keeps exec output, pid, and exit code", async () => {
    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
    });
    expect(tunnel?.session.welcome.nodeId).toBe(NODE_ID);
    if (!tunnel) throw new Error("expected a tunnel");
    daemon = await serveRemoteDaemon(CONNECTION_ID, tunnel);

    const stdout: string[] = [];
    const stderr: string[] = [];
    vi.spyOn(process.stdout, "write").mockImplementation((chunk) => {
      stdout.push(String(chunk));
      return true;
    });
    vi.spyOn(process.stderr, "write").mockImplementation((chunk) => {
      stderr.push(String(chunk));
      return true;
    });
    const notices: string[] = [];
    vi.spyOn(console, "error").mockImplementation((message: unknown) => {
      notices.push(String(message));
    });

    const outcome = await runDesktopRemoteExec({
      connectionId: CONNECTION_ID,
      command: "printf 'alpha\\n'; exit 3",
      cwd: "/tmp",
      reason: "Check exit codes",
      socketPath: daemon.socketPath,
    });

    expect(outcome.exitCode).toBe(3);
    expect(outcome.status).toMatchObject({
      pid: 4242,
      stdoutBytes: 9000,
      stderrBytes: 6,
      stdoutTruncatedRemote: true,
      remoteStdoutPath: REMOTE_STDOUT,
    });
    expect(stdout.join("")).toBe("alpha\n");
    expect(stderr.join("")).toBe("err-a\n");
    // Output past the transfer limit stays on the computer, like legacy.
    expect(notices).toStrictEqual([
      `[okou remote exec: remote output exceeded transfer limit (2097152B); full remote output at ${REMOTE_STDOUT} — inspect via \`okou remote exec\` (rg/sed/tail) or fetch with \`okou remote download\`]`,
    ]);
    expect(calls).toHaveLength(1);
    expect(calls[0]?.head).toContain("POST /v1/exec HTTP/1.1");
    expect(calls[0]?.head).toContain("Upgrade: okou-exec/1");
    expect(calls[0]?.head).toContain("Authorization: Bearer ticket");
    expect(calls[0]?.head).toContain("X-Okou-Reason: Check exit codes");
    // The run's chat thread labels the command in the Desktop activity log.
    expect(calls[0]?.head).toContain("X-Okou-Thread-Id: thread-1");
    expect(calls[0]?.head).toContain("X-Okou-Thread-Title: 检查日志");
    expect(calls[0]?.body).toStrictEqual({
      script: "printf 'alpha\\n'; exit 3",
      cwd: "/tmp",
      maxTransferBytes: 2_097_152,
    });
  });

  it("renews the ticket before it expires and sends the renewed ticket with the next command", async () => {
    const issued = [
      // Expires in 61 s, so renewal is due almost at once.
      { ticket: "first-ticket", ttlSeconds: 61 },
      { ticket: "renewed-ticket", ttlSeconds: 300 },
    ];
    const nodePort = (node.address() as AddressInfo).port;
    server.use(
      http.post("http://localhost:3000/api/node-tunnel/tickets", () => {
        const next = issued.shift() ?? { ticket: "later", ttlSeconds: 300 };
        return HttpResponse.json({
          ticket: next.ticket,
          ticketExp: Math.floor(Date.now() / 1000) + next.ttlSeconds,
          nodeId: NODE_ID,
          localPort: nodePort,
        });
      }),
    );
    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
    });
    if (!tunnel) throw new Error("expected a tunnel");
    daemon = await serveRemoteDaemon(CONNECTION_ID, tunnel);

    await vi.waitFor(
      () => {
        expect(tunnel?.ticket()).toBe("renewed-ticket");
      },
      { timeout: 3000 },
    );
    expect(reauths).toStrictEqual(["renewed-ticket"]);

    vi.spyOn(process.stdout, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(process.stderr, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(console, "error").mockImplementation(() => {});
    const outcome = await runDesktopRemoteExec({
      connectionId: CONNECTION_ID,
      command: "true",
      reason: "Check the renewed ticket",
      socketPath: daemon.socketPath,
    });

    expect(outcome.exitCode).toBe(3);
    expect(calls[0]?.head).toContain("Authorization: Bearer renewed-ticket");
  });

  it("stops the daemon when the node closes the session, so the next command opens a new tunnel", async () => {
    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
    });
    if (!tunnel) throw new Error("expected a tunnel");
    const first = await serveRemoteDaemon(CONNECTION_ID, tunnel);
    daemon = first;
    await expect(pingDaemon(first.socketPath)).resolves.toBe(true);

    for (const client of node.clients) {
      client.close(1000, "shutdown");
    }
    await expect(tunnel.session.closed).resolves.toBeDefined();
    await vi.waitFor(() => {
      expect(existsSync(first.socketPath)).toBe(false);
    });
    await expect(pingDaemon(first.socketPath)).resolves.toBe(false);

    // What `ensureRemoteDaemon` does next: a new tunnel and daemon serve the
    // command.
    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
    });
    if (!tunnel) throw new Error("expected a tunnel");
    daemon = await serveRemoteDaemon(CONNECTION_ID, tunnel);
    vi.spyOn(process.stdout, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(process.stderr, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(console, "error").mockImplementation(() => {});
    const outcome = await runDesktopRemoteExec({
      connectionId: CONNECTION_ID,
      command: "true",
      reason: "Run after the node restarted",
      socketPath: daemon.socketPath,
    });

    expect(outcome.exitCode).toBe(3);
  });

  /**
   * Runs `okou remote exec` in this process against a daemon that already
   * serves the connection, and returns what the failing command printed.
   */
  async function runFailingExecCommand() {
    vi.stubEnv("OKOU_TOKEN", createSandboxToken(["computer-use:shell:write"]));
    server.use(
      http.get(DIRECTORY_URL, () => {
        return HttpResponse.json({
          chatThreadId: "a0000000-0000-4000-8000-000000000001",
          devices: [
            {
              id: "b0000000-0000-4000-8000-000000000001",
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
    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
    });
    if (!tunnel) throw new Error("expected a tunnel");
    daemon = await serveRemoteDaemon(CONNECTION_ID, tunnel);

    const printed: string[] = [];
    vi.spyOn(console, "error").mockImplementation((...args: unknown[]) => {
      printed.push(args.map(String).join(" "));
    });
    const exitSpy = vi.spyOn(process, "exit").mockImplementation(() => {
      throw new Error("process.exit called");
    });
    await expect(
      createRemoteCommand().parseAsync([
        "node",
        "okou",
        "exec",
        "--connection-id",
        CONNECTION_ID,
        "--reason",
        "Check exit codes",
        "true",
      ]),
    ).rejects.toThrow("process.exit called");
    return { printed: printed.join("\n"), exitSpy };
  }

  it("prints the node's refusal and exits 1 when the node rejects the exec request", async () => {
    answer = "rejected";

    const { printed, exitSpy } = await runFailingExecCommand();

    expect(printed).toContain("This ticket does not allow svc:exec");
    expect(exitSpy).toHaveBeenCalledWith(1);
    expect(calls).toHaveLength(1);
  });

  it("prints the reset and exits 1 when the node resets the stream before the command exits", async () => {
    answer = "reset";

    const { printed, exitSpy } = await runFailingExecCommand();

    expect(printed).toContain("The node is restarting");
    expect(exitSpy).toHaveBeenCalledWith(1);
  });

  /**
   * Speaks the `__rsh` bridge's side of the daemon socket: one request line,
   * then rsync's raw stdio. Resolves with everything the daemon sent back.
   */
  function runRsyncSession(socketPath: string, stdin: string): Promise<string> {
    return new Promise<string>((resolve, reject) => {
      const socket = createConnection({
        path: socketPath,
        allowHalfOpen: true,
      });
      const chunks: Buffer[] = [];
      socket.on("data", (chunk: Buffer) => {
        chunks.push(chunk);
      });
      socket.on("end", () => {
        resolve(Buffer.concat(chunks).toString("utf8"));
      });
      socket.on("error", reject);
      socket.write(
        `${JSON.stringify({
          type: "rsync",
          args: ["--server", "--sender", "-rlt", ".", "/remote/report.txt"],
          reason: "Fetch the report",
        })}\n`,
      );
      socket.end(stdin);
    });
  }

  it("bridges an rsync session to an argv exec on the node in both directions", async () => {
    answer = "echo";
    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
    });
    if (!tunnel) throw new Error("expected a tunnel");
    daemon = await serveRemoteDaemon(CONNECTION_ID, tunnel);

    const received = await runRsyncSession(daemon.socketPath, "from-sandbox");

    expect(received).toBe('{"ok":true}\nfrom-node:from-sandbox');
    expect(calls).toHaveLength(1);
    expect(calls[0]?.head).toContain("POST /v1/exec HTTP/1.1");
    expect(calls[0]?.head).toContain("X-Okou-Reason: Fetch the report");
    expect(calls[0]?.head).toContain("X-Okou-Thread-Id: thread-1");
    expect(calls[0]?.body).toStrictEqual({
      argv: [
        "rsync",
        "--server",
        "--sender",
        "-rlt",
        ".",
        "/remote/report.txt",
      ],
    });
  });

  it("tells the rsync bridge why the node refused the transfer", async () => {
    answer = "rejected";
    tunnel = await openCliTunnel({
      connectionId: CONNECTION_ID,
      services: ["svc:exec"],
    });
    if (!tunnel) throw new Error("expected a tunnel");
    daemon = await serveRemoteDaemon(CONNECTION_ID, tunnel);

    const received = await runRsyncSession(daemon.socketPath, "");

    expect(received).toBe(
      '{"ok":false,"error":"This ticket does not allow svc:exec"}\n',
    );
  });

  // N2: remove with the legacy `remote` pipe mode.
  it("asks for a legacy remote pipe in the daemon entry when the API reports a computer without the node tunnel", async () => {
    const grantRequests: unknown[] = [];
    server.use(
      http.post("http://localhost:3000/api/node-tunnel/tickets", () => {
        return HttpResponse.json(
          {
            error: {
              code: "NODE_TUNNEL_UNSUPPORTED",
              message: "This computer does not support the node tunnel yet",
            },
          },
          { status: 409 },
        );
      }),
      http.post(
        "http://localhost:3000/api/computer-use/shell/pipes",
        async ({ request }) => {
          grantRequests.push(await request.json());
          return HttpResponse.json(
            {
              error: {
                code: "REMOTE_DEVICE_ACCESS_REQUIRED",
                message: "Remote Device access is required",
              },
            },
            { status: 403 },
          );
        },
      ),
    );

    await expect(runRemoteDaemonProcess(CONNECTION_ID)).rejects.toThrow(
      "Remote Device access is required",
    );

    expect(grantRequests).toStrictEqual([
      { hostId: CONNECTION_ID, port: REMOTE_PIPE_PORT, mode: "remote" },
    ]);
  });
});
