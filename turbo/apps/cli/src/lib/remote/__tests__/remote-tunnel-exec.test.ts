import { spawnSync } from "node:child_process";
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { once } from "node:events";
import { createConnection, createServer, type Socket } from "node:net";
import {
  EXEC_MESSAGE,
  ExecMessageDecoder,
  encodeExecMessage,
} from "@okouai/core/node-tunnel/exec-codec";
import {
  TestNode,
  type TestStream,
  encodeJson,
} from "@okouai/core/node-tunnel/__tests__/test-node";
import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { startTunnelSession } from "@okouai/core/node-tunnel/session";
import type { IrohV3Dial } from "@okouai/core/node-tunnel/v3/local";
import { createRemoteCommand } from "../../../commands/remote";
import {
  desktop,
  tickets,
  target,
  endpointId,
} from "../../../commands/__tests__/forwarding";
import { randomUUID } from "node:crypto";
import { capturedRunToken } from "../../../test/fixtures/captured-run-token";
import { testContext } from "../../../test/cli-context";
import {
  requestDaemon,
  pingDaemon,
  serveRemoteDaemon,
  type RemoteDaemonHandle,
} from "../daemon";
import { handleTunnelRsyncRequest } from "../tunnel-daemon";
import { runDesktopRemoteExec } from "../exec-client";
import { openCliTunnel, openThreadTunnel, type CliTunnel } from "../tunnel";

const cli = testContext();
const DEVICE_ID = "11111111-1111-4111-8111-111111111111";
const NODE_ID = "6f1c2b8e-3d4a-4f5b-9c6d-7e8f9a0b1c2d";
const encoder = new TextEncoder();

interface ExecCall {
  readonly head: string;
  readonly body: unknown;
}

const REMOTE_STDOUT = "/tmp/okou-remote-host-501/job/stdout";

type AgentPeer = (method: string, params: Record<string, unknown>) => unknown;

/** What the node does with the exec request. */
type NodeAnswer =
  | AgentPeer
  | "result"
  | "rejected"
  | "reset"
  | "interrupted"
  | "echo"
  | "download";

async function serveAgent(
  stream: TestStream,
  reader: ReadableStreamDefaultReader<Uint8Array>,
  respond: AgentPeer,
) {
  const input = new ExecMessageDecoder();
  let pending = "";
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return;
    for (const message of input.push(value)) {
      if (message.type === EXEC_MESSAGE.STDIN_EOF) {
        stream.send(
          encodeExecMessage(
            EXEC_MESSAGE.EXIT,
            encodeJson({ code: 0, signal: null, timedOut: false }),
          ),
        );
        stream.end();
        return;
      }
      pending += Buffer.from(message.payload).toString();
      if (!pending.endsWith("\n")) continue;
      const { id, method, params } = JSON.parse(pending);
      pending = "";
      const result = respond(method, params);
      if (result === undefined) {
        stream.reset();
        return;
      }
      const response = Buffer.from(
        JSON.stringify({ jsonrpc: "2.0", id, result }) + "\n",
      );
      // A response may span multiple stdout messages.
      stream.send(
        encodeExecMessage(EXEC_MESSAGE.STDOUT, response.subarray(0, 6)),
      );
      stream.send(encodeExecMessage(EXEC_MESSAGE.STDOUT, response.subarray(6)));
    }
  }
}

function sendDownload(stream: TestStream) {
  const frame = encodeExecMessage(EXEC_MESSAGE.STDOUT, new Uint8Array(65536));
  for (let i = 0; i < 12; i++) stream.send(frame);
  stream.send(
    encodeExecMessage(
      EXEC_MESSAGE.EXIT,
      encodeJson({ code: 0, signal: null, timedOut: false }),
    ),
  );
  stream.end();
}

/**
 * V3 peer that answers svc:exec with a fixed script result, refuses the
 * request, resets the stream after the command started, or echoes the
 * command's stdin back on stdout. It accepts every `reauth` and records its
 * ticket.
 */
function startExecNode(
  calls: ExecCall[],
  answer: () => NodeAnswer,
  reauths: string[],
) {
  const clients = new Set<TestNode>();
  const dial: IrohV3Dial = async (options) => {
    const node = new TestNode({
      onClose(closed) {
        clients.delete(closed);
      },
      control(request) {
        if (request.type === "reauth") {
          reauths.push(String(request.ticket));
          return {
            type: "reauthOk",
            ticketExp: Math.floor(Date.now() / 1000) + 300,
          };
        }
        return {
          type: "welcome",
          version: 3,
          endpointId,
          nodeId: NODE_ID,
          kind: request.ticket === "peer" ? "sandbox" : "standalone",
          nodeVersion: "1.7.0",
          services: [
            request.ticket === "network" ? "svc:network" : "svc:control",
          ],
          limits: {
            maxStreams: 128,
          },
          sessionId: "session",
          ticketExp:
            Math.floor(Date.now() / 1000) +
            (request.ticket === "first-ticket" ? 61 : 300),
        };
      },
      async open(stream, route) {
        await stream.accept();
        const reader = stream.body().readable.getReader();
        let request = Buffer.alloc(0);
        for (;;) {
          const { done, value } = await reader.read();
          if (done) return;
          request = Buffer.concat([request, value]);
          const headEnd = request.indexOf("\r\n\r\n");
          if (headEnd === -1) continue;
          const head = request.toString("utf8", 0, headEnd);
          if (tryRespondControlHttp(route, stream, encoder)) return;
          const length = Number(/Content-Length: (\d+)/i.exec(head)?.[1] ?? 0);
          const body = request.subarray(headEnd + 4);
          if (body.length < length) continue;
          calls.push({
            head,
            body: JSON.parse(body.toString("utf8", 0, length)),
          });
          break;
        }
        const upgraded = encoder.encode(
          "HTTP/1.1 101 Switching Protocols\r\nUpgrade: okou-exec/1\r\n\r\n",
        );
        const peer = answer();
        if (typeof peer === "function") {
          stream.send(upgraded);
          return serveAgent(stream, reader, peer);
        }
        if (answer() === "rejected") {
          const refusal = encoder.encode(
            JSON.stringify({
              error: {
                code: "policy_denied",
                message: "This ticket does not allow svc:exec",
              },
            }),
          );
          stream.send(
            encoder.encode(
              `HTTP/1.1 403 Forbidden\r\nContent-Type: application/json\r\nContent-Length: ${refusal.byteLength}\r\n\r\n`,
            ),
          );
          stream.send(refusal);
          stream.end();
          return;
        }
        if (answer() === "download") {
          stream.send(upgraded);
          sendDownload(stream);
          return;
        }
        if (answer() === "echo") {
          const input = new ExecMessageDecoder();
          const chunks: Uint8Array[] = [];
          stream.send(upgraded);
          for (;;) {
            const { done, value } = await reader.read();
            if (done) return;
            for (const message of input.push(value)) {
              if (message.type === EXEC_MESSAGE.STDIN)
                chunks.push(message.payload);
              if (message.type !== EXEC_MESSAGE.STDIN_EOF) continue;
              stream.send(
                encodeExecMessage(
                  EXEC_MESSAGE.STDOUT,
                  Buffer.concat([Buffer.from("from-node:"), ...chunks]),
                ),
              );
              stream.send(
                encodeExecMessage(
                  EXEC_MESSAGE.EXIT,
                  encodeJson({ code: 0, signal: null, timedOut: false }),
                ),
              );
              stream.end();
              return;
            }
          }
        }
        if (answer() === "reset") {
          stream.send(upgraded);
          stream.reset();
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
            encodeJson({
              stream: "stdout",
              bytesSent: 6,
              path: REMOTE_STDOUT,
            }),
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
        if (answer() === "interrupted") messages.pop(); // Lost EXIT after STARTED.
        for (const message of messages) stream.send(message);
        stream.end();
      },
    });
    clients.add(node);
    return startTunnelSession(node, {
      ...options,
      expectedEndpointId: options.target.endpointId,
    });
  };
  return {
    clients,
    dial,
    close() {
      for (const client of clients) client.close();
    },
  };
}

function tryRespondControlHttp(
  route: { readonly target?: string; readonly operation?: string },
  stream: TestStream,
  encoder: InstanceType<typeof TextEncoder>,
): boolean {
  if (route.target !== "svc:control") return false;
  if (route.operation === "resources") {
    const data = JSON.stringify({ cores: 8 });
    stream.send(
      encoder.encode(
        `HTTP/1.1 200 OK\r\nContent-Length: ${data.length}\r\n\r\n${data}`,
      ),
    );
    stream.end();
    return true;
  }
  return false;
}

describe("okou remote exec over the node tunnel", () => {
  let node: ReturnType<typeof startExecNode>;
  let tunnel: CliTunnel | null = null;
  let daemon: RemoteDaemonHandle | null = null;
  const calls: ExecCall[] = [];
  const reauths: string[] = [];
  let answer: NodeAnswer = "result";

  beforeEach(async () => {
    calls.length = 0;
    reauths.length = 0;
    answer = "result";
    vi.stubEnv("TMPDIR", await cli.directory());
    node = startExecNode(
      calls,
      () => {
        return answer;
      },
      reauths,
    );
    cli.use(
      http.post(tickets, () => {
        return HttpResponse.json({
          service: "control",
          ticket: "ticket",
          ticketExp: Math.floor(Date.now() / 1000) + 300,
          target: target(NODE_ID),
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
    vi.restoreAllMocks();
  });

  it("runs a Thread command with an exec-only grant and preserves its working directory", async () => {
    vi.stubEnv(
      "OKOU_TOKEN",
      capturedRunToken(
        ["sandbox-node:publish", "computer-use:shell:write"],
        randomUUID(),
      ),
    );
    const grants: unknown[] = [];
    cli.use(
      http.post(tickets, async ({ request }) => {
        grants.push([
          new URL(request.url).searchParams.get("service"),
          await request.json(),
        ]);
        return HttpResponse.json({
          ticket: "peer",
          ticketExp: Math.floor(Date.now() / 1000) + 60,
          target: { ...target(NODE_ID), runId: randomUUID() },
        });
      }),
    );
    tunnel = await openThreadTunnel(NODE_ID, "svc:exec", node.dial);
    daemon = await serveRemoteDaemon(NODE_ID, tunnel, "thread-exec");
    const stdout = vi.spyOn(process.stdout, "write").mockReturnValue(true);
    const stderr = vi.spyOn(process.stderr, "write").mockReturnValue(true);
    const result = await cli.runCli([
      "remote",
      "exec",
      "--thread-id",
      NODE_ID,
      "--reason",
      "Check output",
      "--cwd",
      "/tmp",
      "printf alpha",
    ]);
    expect(result.code).toBe(3);
    expect(stdout).toHaveBeenCalledWith(Buffer.from("alpha\n"));
    expect(stderr).toHaveBeenCalledWith(Buffer.from("err-a\n"));
    expect(calls[0]?.body).toMatchObject({
      script: "printf alpha",
      cwd: "/tmp",
    });
    expect(grants).toEqual([
      ["sandbox", { threadId: NODE_ID, target: "svc:exec" }],
    ]);
  });

  const home = {
    name: "home",
    address: "t1b",
    labels: { agent: "antigravity", okou: "home" },
    argv: ["/usr/local/bin/agy", "--no-server"],
    keep: false,
    state: "live",
    turn: 3,
    status: { state: "idle" },
  };

  async function localAgent(peer: AgentPeer) {
    const deviceId = desktop(cli);
    answer = peer;
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId,
      service: "control",
      services: ["svc:exec"],
    });
    daemon = await serveRemoteDaemon(deviceId, tunnel, "control");
    return (action: string, ...args: string[]) => {
      return cli.runCli([
        "remote",
        "agent",
        action,
        "--device-id",
        deviceId,
        "--json",
        ...args,
      ]);
    };
  }

  it.runIf(process.platform === "linux")(
    "uses the login profile's Core and keeps startup I/O off the RPC stream",
    async () => {
      const dir = await cli.directory();
      const tools = `${dir}/.local/share/okou/agent-tools`;
      mkdirSync(tools, { recursive: true });
      writeFileSync(
        `${dir}/login`,
        `#!/bin/sh
test "$1 $2 $3" = "-l -i -c" || exit 1
echo Welcome
if read -r line; then exit 2; fi
export XDG_STATE_HOME="$HOME/profile"
exec /bin/sh -c "$4"
`,
        { mode: 0o700 },
      );
      writeFileSync(
        `${tools}/herdr-core`,
        `#!/bin/sh
test "$1" = connect && test "$XDG_STATE_HOME" = "$HOME/profile" || exit 3
exec /bin/cat
`,
        { mode: 0o700 },
      );
      const run = await localAgent(() => {
        return { terminals: [] };
      });
      expect((await run("list")).code).toBe(0);
      const { argv } = calls[0]!.body as { argv: [string, ...string[]] };
      const input =
        '{"jsonrpc":"2.0","id":1,"method":"terminal.list","params":{}}\n';
      const result = spawnSync(argv[0], argv.slice(1), {
        env: { HOME: dir, SHELL: `${dir}/login` },
        input,
        encoding: "utf8",
      });
      expect(result.status, result.stderr).toBe(0);
      expect(result.stdout).toBe(input);
    },
  );

  it("lists only live local coding agents and reads a named screen", async () => {
    const old = {
      ...home,
      labels: { agent: home.labels.agent, kantutani: NODE_ID },
    };
    const run = await localAgent((method, params) => {
      if (method === "terminal.list")
        return {
          terminals: [
            old,
            { ...home, name: "shell", labels: {} },
            { ...home, address: "peer/t1" },
          ],
        };
      if (method === "terminal.get" && params.terminal === "home") return old;
      if (
        method === "terminal.read" &&
        params.terminal === home.address &&
        params.lines === 5
      )
        return { text: "Ready", complete: true };
    });
    const listed = await run("list");
    expect(JSON.parse(listed.stdout)).toEqual([
      { name: "home", agent: "antigravity", turn: 3, status: "idle" },
    ]);
    const status = await run("status", "--name", "home");
    expect(JSON.parse(status.stdout)).toMatchObject({
      name: "home",
      status: "idle",
    });
    const read = await run("read", "--name", "home", "--lines", "5");
    expect(JSON.parse(read.stdout)).toMatchObject({
      text: "Ready",
      complete: true,
    });
  });

  it("sends plain text once over exec stdin and returns the completed turn screen", async () => {
    const text = "hi '你好'\n$(example)";
    const inputs: unknown[] = [];
    const run = await localAgent((method, params) => {
      if (method === "terminal.get" && params.terminal === "home")
        return inputs.length
          ? { ...home, status: { state: "done" }, turn: 4 }
          : home;
      if (method === "terminal.send") {
        inputs.push(params);
        return {
          turn: 3,
          started: true,
          wait: {
            terminal: home.address,
            ended: true,
            reason: "status",
            turn: 4,
            status: "done",
          },
        };
      }
      if (method === "terminal.read" && params.terminal === home.address)
        return { text: "Hello!", complete: true };
    });
    const result = await run(
      "send",
      "--name",
      "home",
      "--text",
      text,
      "--wait",
    );
    expect(result.code, result.stderr).toBe(0);
    expect(JSON.parse(result.stdout)).toMatchObject({
      sent: true,
      name: "home",
      turn: 4,
      screen: "Hello!",
      wait: { ended: true, status: "done" },
    });
    expect(inputs).toEqual([
      { terminal: home.address, text, wait: true, if: "idle" },
    ]);
    expect(JSON.stringify(calls)).not.toContain("example");
  });

  it("reports a timeout without returning an earlier turn's screen", async () => {
    const methods: string[] = [];
    const run = await localAgent((method) => {
      methods.push(method);
      if (method === "terminal.get") return home;
      if (method === "terminal.send") {
        return {
          turn: 3,
          started: true,
          wait: {
            terminal: home.address,
            ended: false,
            reason: "timeout",
            turn: 3,
            status: "working",
          },
        };
      }
    });
    const result = await run(
      "send",
      "--name",
      "home",
      "--text",
      "hi",
      "--wait",
    );
    const reply = JSON.parse(result.stdout);
    expect(reply).toMatchObject({
      sent: true,
      wait: { ended: false, reason: "timeout" },
    });
    expect(reply).not.toHaveProperty("screen");
    expect(methods).toEqual(["terminal.get", "terminal.send", "terminal.get"]);
  });

  it("withholds a screen when a name has been reused during the read", async () => {
    let address = home.address;
    const run = await localAgent((method) => {
      if (method === "terminal.get") return { ...home, address };
      address = "t99";
      return { text: "previous work", complete: true };
    });
    const result = await run("read", "--name", "home");
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("Agent session changed");
    expect(result.stdout).toBe("");
  });

  it("never submits input to a blocked prompt", async () => {
    const input: unknown[] = [];
    const run = await localAgent((method, params) => {
      if (method === "terminal.send") input.push(params);
      return { ...home, status: { state: "blocked" } };
    });
    const result = await run("send", "--name", "home", "--text", "hi");
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("Agent session home is blocked");
    expect(input).toEqual([]);
  });

  it("describes remote agent commands and missing targets using agent session wording", async () => {
    const agent = createRemoteCommand().commands.find((cmd) => {
      return cmd.name() === "agent";
    });
    expect(agent?.helpInformation()).toContain("live agent sessions");
    const run = await localAgent(() => {
      return { ...home, name: "other" };
    });
    const invalid = await run("status", "--name", "/bad/path");
    expect(invalid.code).toBe(1);
    expect(invalid.stderr).toContain("Supply an exact agent session name");
    const missing = await run("status", "--name", "home");
    expect(missing.code).toBe(1);
    expect(missing.stderr).toContain(
      "No matching live agent session named home.",
    );
  });

  it("does not repeat a send when the connection drops after input", async () => {
    const inputs: unknown[] = [];
    const run = await localAgent((method, params) => {
      if (method === "terminal.get") return home;
      inputs.push(params.text);
      return undefined;
    });
    const result = await run("send", "--name", "home", "--text", "hi");
    expect(result.code).toBe(1);
    expect(result.stderr).toContain("Do not resend");
    expect(inputs).toEqual(["hi"]);
  });

  it("uses one Control socket for resource and exec requests with a separate Network daemon", async () => {
    cli.use(
      http.post(tickets, ({ request }) => {
        const service = new URL(request.url).searchParams.get("service");
        return HttpResponse.json({
          ticket: service,
          service,
          ticketExp: Math.floor(Date.now() / 1000) + 300,
          target: target(NODE_ID),
        });
      }),
    );
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec", "svc:fs", "svc:meta", "svc:resources"],
    });
    daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "control");
    const network = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "network",
      services: ["tcp"],
    });
    const forward = await serveRemoteDaemon(DEVICE_ID, network, "network");
    try {
      expect(forward.socketPath).not.toBe(daemon.socketPath);
      const snapshot = () => {
        return requestDaemon(DEVICE_ID, {
          type: "resources",
          reason: "Inspect CPU",
        });
      };
      const [first, result] = await Promise.all([
        snapshot(),
        runDesktopRemoteExec({
          deviceId: DEVICE_ID,
          service: "control",
          command: "check",
          reason: "Verify shared connection",
        }),
      ]);
      expect(first).toStrictEqual({ cores: 8 });
      expect(result.exitCode).toBe(3);
      const transfer = await runRsyncSession(daemon.socketPath, "");
      expect(JSON.parse(transfer)).toMatchObject({ ok: false });
      expect(node.clients.size).toBe(2);
      await forward.close();
      await expect(snapshot()).resolves.toStrictEqual({ cores: 8 });
      expect(calls).toHaveLength(1);
    } finally {
      await forward.close();
    }
  });

  it("runs the command through the Control service and keeps exec output, pid, and exit code", async () => {
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec"],
    });
    expect(tunnel.session.welcome.nodeId).toBe(NODE_ID);
    daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "control");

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
      deviceId: DEVICE_ID,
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
    expect(notices.join("\n")).toContain(
      "exited (code=3, stdout=9000B, stderr=6B)",
    );
    expect(notices.join("\n")).toContain(
      `Full output on device: ${REMOTE_STDOUT}`,
    );
    expect(calls).toHaveLength(1);
    expect(calls[0]?.head).toContain("POST /v1/exec HTTP/1.1");
    expect(calls[0]?.head).toContain("Upgrade: okou-exec/1");
    expect(calls[0]?.head).toContain("X-Okou-Reason: Check exit codes");
    // The run's chat thread labels the command in the Desktop activity log.
    expect(calls[0]?.head).toContain("X-Okou-Thread-Id: thread-1");
    expect(calls[0]?.head).toContain("X-Okou-Thread-Title: 检查日志");
    expect(calls[0]?.body).toStrictEqual({
      script: "printf 'alpha\\n'; exit 3",
      cwd: "/tmp",
      maxTransferBytes: 16_384,
      previewBytes: 16_384,
    });
  });

  it("renews the session before expiry and runs the next command on it", async () => {
    const issued = [
      // Expires in 61 s, so renewal is due almost at once.
      { ticket: "first-ticket", ttlSeconds: 61 },
      { ticket: "renewed-ticket", ttlSeconds: 300 },
    ];
    const endpoints: (string | null)[] = [];
    cli.use(
      http.post(tickets, ({ request }) => {
        endpoints.push(new URL(request.url).searchParams.get("renewEndpoint"));
        const next = issued.shift() ?? { ticket: "later", ttlSeconds: 300 };
        return HttpResponse.json({
          service: "control",
          ticket: next.ticket,
          ticketExp: Math.floor(Date.now() / 1000) + next.ttlSeconds,
          target: target(NODE_ID),
        });
      }),
    );
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec"],
    });
    daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "control");

    await vi.waitFor(
      () => {
        expect(reauths).toEqual(["renewed-ticket"]);
      },
      { timeout: 3000 },
    );
    expect(endpoints).toStrictEqual([null, endpointId]);

    vi.spyOn(process.stdout, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(process.stderr, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(console, "error").mockImplementation(() => {});
    const outcome = await runDesktopRemoteExec({
      deviceId: DEVICE_ID,
      command: "true",
      reason: "Check the renewed ticket",
      socketPath: daemon.socketPath,
    });

    expect(outcome.exitCode).toBe(3);
    expect(calls).toHaveLength(1);
  });

  it("stops the daemon when the node closes the session, so the next command opens a new tunnel", async () => {
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec"],
    });
    const first = await serveRemoteDaemon(DEVICE_ID, tunnel, "control");
    daemon = first;
    await expect(pingDaemon(first.socketPath)).resolves.toBe(true);

    for (const client of node.clients) {
      client.close("shutdown");
    }
    await expect(tunnel.session.closed).resolves.toBeDefined();
    await vi.waitFor(() => {
      expect(existsSync(first.socketPath)).toBe(false);
    });
    await expect(pingDaemon(first.socketPath)).resolves.toBe(false);

    // What `ensureRemoteDaemon` does next: a new tunnel and daemon serve the
    // command.
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec"],
    });
    daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "control");
    vi.spyOn(process.stdout, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(process.stderr, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(console, "error").mockImplementation(() => {});
    const outcome = await runDesktopRemoteExec({
      deviceId: DEVICE_ID,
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
  async function runFailingExecCommand(...options: string[]) {
    const deviceId = desktop(cli);
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId,
      service: "control",
      services: ["svc:exec"],
    });
    daemon = await serveRemoteDaemon(deviceId, tunnel, "control");

    return cli.runCli([
      "remote",
      "exec",
      "--device-id",
      deviceId,
      "--reason",
      "Check exit codes",
      ...options,
      "printf '检查'",
    ]);
  }

  it("waits for exit after exceeding the display budget with an explicit raw transfer limit", async () => {
    const stdout: string[] = [];
    vi.spyOn(process.stdout, "write").mockImplementation((chunk) => {
      stdout.push(String(chunk));
      return true;
    });
    const { stderr, code } = await runFailingExecCommand(
      "--max-output",
      "3",
      "--max-transfer",
      "256",
    );

    expect(code).toBe(3);
    expect(stdout.join("")).toBe("alp");
    expect(stderr).toContain(REMOTE_STDOUT);
    expect(
      calls.map((call) => {
        return call.body;
      }),
    ).toStrictEqual([{ script: "printf '检查'", maxTransferBytes: 256 }]);
  });

  it("keeps --out byte-oriented when no transfer limit was specified", async () => {
    const file = `${await cli.directory()}/captured`;
    vi.spyOn(process.stdout, "write").mockReturnValue(true);
    vi.spyOn(process.stderr, "write").mockReturnValue(true);
    const { code } = await runFailingExecCommand("--out", file);
    expect(code).toBe(3);
    expect(readFileSync(file, "utf8")).toBe("alpha\n");
    expect(
      calls.map((call) => {
        return call.body;
      }),
    ).toStrictEqual([{ script: "printf '检查'", maxTransferBytes: 2_097_152 }]);
  });

  it("prints the node's refusal and exits 1 when the node rejects the exec request", async () => {
    answer = "rejected";

    const { stderr, code } = await runFailingExecCommand();

    expect(stderr).toContain("This ticket does not allow svc:exec");
    expect(code).toBe(1);
    expect(calls).toHaveLength(1);
  });

  it("prints the reset and exits 1 when the node resets the stream before the command exits", async () => {
    answer = "reset";

    const { stderr, code } = await runFailingExecCommand();

    expect(stderr).toMatch(/reset/i);
    expect(code).toBe(1);
    expect(calls).toMatchObject([{ body: { script: "printf '检查'" } }]);
  });

  it("reports an unknown outcome without replaying a started command on disconnect", async () => {
    answer = "interrupted";
    const { stderr, code } = await runFailingExecCommand();
    expect(code).toBe(1);
    expect(stderr).toContain("Command outcome unknown (pid=4242)");
    expect(calls).toHaveLength(1);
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
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec"],
    });
    daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "rsync");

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

  it("releases a blocked rsync bridge when its local socket closes", async () => {
    answer = "download";
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec"],
    });
    const path = (await cli.directory()) + "/test.sock";
    const server = createServer({ allowHalfOpen: true });
    const connected = new Promise<Socket>((resolve) => {
      server.once("connection", resolve);
    });
    server.listen(path);
    await once(server, "listening");
    const client = createConnection(path);
    const socket = await connected;
    try {
      const transfer = handleTunnelRsyncRequest(
        tunnel,
        {
          type: "rsync",
          args: ["--server", "--sender", ".", "/remote/report.txt"],
        },
        socket,
        Buffer.alloc(0),
        () => {},
      );
      // The client never reads. Close during backpressure, before drain.
      await expect
        .poll(() => {
          return socket.writableNeedDrain;
        })
        .toBe(true);
      socket.destroy();
      await transfer;
      await expect(tunnel.session.reauth("next")).resolves.toBeUndefined();
    } finally {
      socket.destroy();
      client.destroy();
      server.close();
    }
  });

  it("tells the rsync bridge why the node refused the transfer", async () => {
    answer = "rejected";
    tunnel = await openCliTunnel({
      dialV3: node.dial,
      deviceId: DEVICE_ID,
      service: "control",
      services: ["svc:exec"],
    });
    daemon = await serveRemoteDaemon(DEVICE_ID, tunnel, "rsync");

    const received = await runRsyncSession(daemon.socketPath, "");

    expect(received).toBe(
      '{"ok":false,"error":"This ticket does not allow svc:exec"}\n',
    );
  });
});
