import { mkdtemp, rm } from "node:fs/promises";
import type { AddressInfo } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import {
  EXEC_MESSAGE,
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
import { server } from "../../../mocks/server";
import { serveRemoteDaemon, type RemoteDaemonHandle } from "../daemon";
import { runDesktopRemoteExec } from "../exec-client";
import { openCliTunnel, type CliTunnel } from "../tunnel";

const CONNECTION_ID = "11111111-1111-4111-8111-111111111111";
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const encoder = new TextEncoder();
const decoder = new TextDecoder();

interface ExecCall {
  readonly head: string;
  readonly body: unknown;
}

const REMOTE_STDOUT = "/tmp/okou-remote-host-501/job/stdout";

/** Loopback node that answers svc:exec with a fixed script result. */
function startExecNode(calls: ExecCall[]) {
  const wss = new WebSocketServer({
    host: "127.0.0.1",
    port: 0,
    path: "/v1/tunnel",
  });
  wss.on("connection", (socket) => {
    const buffers = new Map<number, string>();
    const send = (type: number, streamId: number, payload?: Uint8Array) => {
      socket.send(encodeFrame(type, streamId, payload));
    };
    socket.on("message", (data: Buffer) => {
      const frame = decodeFrame(new Uint8Array(data));
      if (!frame) return;
      if (frame.type === FRAME.CONTROL) {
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
      const messages = [
        encoder.encode(
          "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
        ),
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

  beforeEach(async () => {
    calls.length = 0;
    workDir = await mkdtemp(join(tmpdir(), "okou-tunnel-"));
    vi.stubEnv("TMPDIR", workDir);
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    node = startExecNode(calls);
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
});
