import { spawnSync } from "node:child_process";
import { randomBytes } from "node:crypto";
import { existsSync, mkdirSync } from "node:fs";
import {
  chmod as chmodAsync,
  mkdtemp as mkdtempAsync,
  readFile as readFileAsync,
  rm as rmAsync,
  writeFile as writeFileAsync,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { ws } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { WebSocketServer, type WebSocket as RelaySocket } from "ws";
import { server } from "../../../mocks/server";
import { buildSignedPipeUrl, connectPipe } from "../../pipe/client";
import type { PipeConnection } from "../../pipe/connection";
import { PIPE_PROTOCOL_VERSION } from "../../pipe/frames";
import { runPipeHost } from "../../pipe/host";
import {
  REMOTE_PIPE_PORT,
  type RemoteJobStatus,
} from "../../pipe/remote-protocol";
import {
  readDaemonLogTail,
  serveRemoteDaemon,
  type RemoteDaemonHandle,
} from "../daemon";
import { runDesktopRemoteExec } from "../exec-client";
import { runDesktopRemoteRsync } from "../rsync-client";

type Role = "client" | "host";

interface TestRelay {
  readonly url: string;
  readonly createPipeUrls: (port?: number) => {
    readonly clientUrl: string;
    readonly hostUrl: string;
  };
  readonly close: () => Promise<void>;
}

const PAIRED = JSON.stringify({ type: "paired" });

function startTestRelay(): Promise<TestRelay> {
  const relayServer = new WebSocketServer({ host: "127.0.0.1", port: 0 });
  const grants = new Map<
    string,
    {
      readonly pipeId: string;
      readonly sub: string;
      readonly port: number;
      readonly exp: number;
      readonly clientSig: string;
      readonly hostSig: string;
    }
  >();
  const pipes = new Map<string, Map<Role, RelaySocket>>();

  relayServer.on("connection", (socket, request) => {
    const url = new URL(request.url ?? "/", "http://relay");
    const role: Role =
      url.searchParams.get("role") === "host" ? "host" : "client";
    const grant = grants.get(url.pathname);
    const expectedSig = role === "host" ? grant?.hostSig : grant?.clientSig;
    if (
      !grant ||
      url.searchParams.get("sub") !== grant.sub ||
      url.searchParams.get("port") !== String(grant.port) ||
      url.searchParams.get("exp") !== String(grant.exp) ||
      url.searchParams.get("sig") !== expectedSig
    ) {
      socket.close(4401, "Unauthorized");
      return;
    }
    const peers = pipes.get(url.pathname) ?? new Map<Role, RelaySocket>();
    pipes.set(url.pathname, peers);
    peers.get(role)?.close(4409, "Replaced");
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
      if (peers.get(role) !== socket) return;
      if (!isBinary) {
        const text = String(data);
        if (text === "ping") {
          socket.send("pong");
          return;
        }
        const msg = JSON.parse(text) as { type?: string; reason?: string };
        if (msg.type === "close") {
          const reason = msg.reason ?? "Pipe closed";
          for (const other of peers.values()) {
            other.send(JSON.stringify({ type: "closed", reason }));
            other.close(1000, reason);
          }
          pipes.delete(url.pathname);
        }
        return;
      }
      const target = peerOf();
      if (target && target.readyState === target.OPEN) {
        target.send(data, { binary: true });
      }
    });
  });

  return new Promise((resolve) => {
    relayServer.once("listening", () => {
      const addr = relayServer.address();
      if (!addr || typeof addr === "string") {
        throw new Error("Expected TCP relay address");
      }
      const relayUrl = `ws://127.0.0.1:${addr.port}`;
      resolve({
        url: relayUrl,
        createPipeUrls(port = REMOTE_PIPE_PORT) {
          const grant = {
            pipeId: randomBytes(24).toString("base64url"),
            sub: "org_test:user_test",
            port,
            exp: Math.floor(Date.now() / 1000) + 3600,
            clientSig: randomBytes(24).toString("base64url"),
            hostSig: randomBytes(24).toString("base64url"),
          };
          grants.set(`/v1/pipes/${grant.pipeId}`, grant);
          return {
            clientUrl: buildSignedPipeUrl(grant, "client", relayUrl),
            hostUrl: buildSignedPipeUrl(grant, "host", relayUrl),
          };
        },
        close() {
          return new Promise<void>((done) => {
            for (const peers of pipes.values()) {
              for (const sock of peers.values()) sock.terminate();
            }
            relayServer.close(() => {
              done();
            });
          });
        },
      });
    });
  });
}

async function waitForStatus(
  statusPath: string,
  predicate: (status: RemoteJobStatus) => boolean,
  timeoutMs = 5_000,
): Promise<RemoteJobStatus> {
  return vi.waitFor(
    async () => {
      const raw = await readFileAsync(statusPath, "utf8");
      const parsed = JSON.parse(raw) as RemoteJobStatus;
      expect(predicate(parsed)).toBe(true);
      return parsed;
    },
    { timeout: timeoutMs, interval: 25 },
  );
}

describe("unified remote transport over okou pipe", () => {
  let relay: TestRelay;
  let workDir: string;
  let connection: PipeConnection | null = null;
  let daemon: RemoteDaemonHandle | null = null;
  let hostRun: Promise<string> | null = null;
  const connectionId = "11111111-1111-4111-8111-111111111111";

  beforeEach(async () => {
    relay = await startTestRelay();
    server.use(
      ws.link(`${relay.url}/*`).addEventListener("connection", ({ server }) => {
        return server.connect();
      }),
    );
    workDir = await mkdtempAsync(join(tmpdir(), "okou-rem-"));
    vi.stubEnv("TMPDIR", workDir);
  });

  afterEach(async () => {
    vi.unstubAllEnvs();
    vi.restoreAllMocks();
    if (daemon) {
      await daemon.close();
      daemon = null;
    }
    if (connection && !connection.closed) {
      connection.close("test cleanup");
    }
    connection = null;
    if (hostRun) {
      await hostRun.catch(() => {});
      hostRun = null;
    }
    await relay.close();
    await rmAsync(workDir, { recursive: true, force: true });
  });

  async function startPair(
    mode: "remote" | "forward" = "remote",
    thread?: { readonly threadId?: string; readonly threadTitle?: string },
  ) {
    const { clientUrl, hostUrl } = relay.createPipeUrls(REMOTE_PIPE_PORT);
    hostRun = runPipeHost(
      hostUrl,
      () => {
        // Silent in tests.
      },
      { mode, activityLogPath: join(workDir, "activity.jsonl") },
    );
    connection = await connectPipe(clientUrl, async () => {
      // Host already started in-process.
    });
    if (mode === "remote") {
      daemon = await serveRemoteDaemon(connectionId, connection, thread);
    }
  }

  it("executes concurrent commands with raw output, exit codes, --cwd, and --out", async () => {
    await startPair("remote");
    const stdoutWrites: string[] = [];
    const stderrWrites: string[] = [];
    vi.spyOn(process.stdout, "write").mockImplementation((chunk) => {
      stdoutWrites.push(String(chunk));
      return true;
    });
    vi.spyOn(process.stderr, "write").mockImplementation((chunk) => {
      stderrWrites.push(String(chunk));
      return true;
    });

    const subDir = join(workDir, "cwd-check");
    mkdirSync(subDir, { recursive: true });
    const outFile = join(workDir, "captured.txt");

    const [a, b, c] = await Promise.all([
      runDesktopRemoteExec({
        connectionId,
        command: "printf 'alpha\\n'; printf 'err-a\\n' >&2",
        reason: "Check stdout and stderr",
        socketPath: daemon?.socketPath,
      }),
      runDesktopRemoteExec({
        connectionId,
        command: "pwd",
        cwd: subDir,
        outFile,
        socketPath: daemon?.socketPath,
      }),
      runDesktopRemoteExec({
        connectionId,
        command: "exit 7",
        socketPath: daemon?.socketPath,
      }),
    ]);

    expect(a.exitCode).toBe(0);
    expect(a.detached).toBe(false);
    expect(b.exitCode).toBe(0);
    expect(c.exitCode).toBe(7);

    const combinedStdout = stdoutWrites.join("");
    expect(combinedStdout).toContain("alpha\n");
    expect(combinedStdout).toContain(subDir);
    expect(combinedStdout).not.toContain('"outputBase64"');
    expect(stderrWrites.join("")).toContain("err-a\n");
    expect((await readFileAsync(outFile, "utf8")).trim()).toBe(subDir);
  });

  it("detaches when a command exceeds --wait and continues streaming into sandbox files", async () => {
    await startPair("remote");
    const stdoutWrites: string[] = [];
    vi.spyOn(process.stdout, "write").mockImplementation((chunk) => {
      stdoutWrites.push(String(chunk));
      return true;
    });
    const stderrErrors: string[] = [];
    vi.spyOn(console, "error").mockImplementation((...args) => {
      stderrErrors.push(args.map(String).join(" "));
    });

    const detachedOutFile = join(workDir, "detached-out.txt");
    const outcome = await runDesktopRemoteExec({
      connectionId,
      command: "printf 'first-line\\n'; sleep 0.3; printf 'second-line\\n'",
      waitSeconds: 0,
      outFile: detachedOutFile,
      socketPath: daemon?.socketPath,
    });

    expect(outcome.detached).toBe(true);
    expect(outcome.exitCode).toBe(0);
    expect(stderrErrors.join("\n")).toContain(outcome.stdoutPath);
    expect(stderrErrors.join("\n")).toContain(outcome.statusPath);

    const finalStatus = await waitForStatus(outcome.statusPath, (s) => {
      return s.state === "exited";
    });
    expect(finalStatus.exitCode).toBe(0);
    const fullStdout = await readFileAsync(outcome.stdoutPath, "utf8");
    expect(fullStdout).toBe("first-line\nsecond-line\n");
    expect(await readFileAsync(detachedOutFile, "utf8")).toBe(
      "first-line\nsecond-line\n",
    );
  });

  it("enforces two-tier truncation (display preview limit and remote transfer limit)", async () => {
    await startPair("remote");
    const stdoutWrites: string[] = [];
    vi.spyOn(process.stdout, "write").mockImplementation((chunk) => {
      stdoutWrites.push(String(chunk));
      return true;
    });
    const stderrErrors: string[] = [];
    vi.spyOn(console, "error").mockImplementation((...args) => {
      stderrErrors.push(args.map(String).join(" "));
    });

    // Generate ~20 KiB of deterministic lines.
    const outcome = await runDesktopRemoteExec({
      connectionId,
      command:
        'node -e \'for (let i = 0; i < 2000; i++) process.stdout.write("line-" + i + "\\n")\'',
      maxOutputBytes: 256,
      maxTransferBytes: 2048,
      socketPath: daemon?.socketPath,
    });

    expect(outcome.detached).toBe(true);
    expect(
      Buffer.byteLength(stdoutWrites.join(""), "utf8"),
    ).toBeLessThanOrEqual(260);

    const finalStatus = await waitForStatus(outcome.statusPath, (s) => {
      return s.state === "exited";
    });
    expect(finalStatus.exitCode).toBe(0);
    expect(finalStatus.stdoutTruncatedRemote).toBe(true);
    expect(finalStatus.remoteStdoutPath).toBeTruthy();

    const localStdout = await readFileAsync(outcome.stdoutPath);
    expect(localStdout.byteLength).toBe(2048);

    const remotePath = finalStatus.remoteStdoutPath;
    if (!remotePath) throw new Error("Expected remoteStdoutPath");
    const remoteFull = await readFileAsync(remotePath, "utf8");
    expect(remoteFull).toContain("line-0\n");
    expect(remoteFull).toContain("line-1999\n");
    expect(Buffer.byteLength(remoteFull, "utf8")).toBe(finalStatus.stdoutBytes);
    await rmAsync(remotePath, { force: true });
  });

  it("stops streaming on pipe disconnect while keeping the remote process alive", async () => {
    await startPair("remote");
    vi.spyOn(process.stdout, "write").mockImplementation(() => {
      return true;
    });
    vi.spyOn(console, "error").mockImplementation(() => {});

    const marker = join(workDir, "survived-disconnect.txt");
    const outcome = await runDesktopRemoteExec({
      connectionId,
      command: `sleep 0.25 && printf 'alive' > '${marker}'`,
      waitSeconds: 0,
      socketPath: daemon?.socketPath,
    });

    // Wait until the remote process has started, then simulate sandbox shutdown.
    await waitForStatus(outcome.statusPath, (s) => {
      return s.pid !== null;
    });
    connection?.close("Sandbox destroyed");
    await hostRun;
    hostRun = null;

    // Wait for the detached remote process to finish writing its marker file.
    await vi.waitFor(
      () => {
        expect(existsSync(marker)).toBe(true);
      },
      { timeout: 3_000, interval: 30 },
    );
    expect(await readFileAsync(marker, "utf8")).toBe("alive");
  });

  it("uploads and downloads files with special characters over pipe via rsync", async () => {
    const hasSystemRsync =
      spawnSync("rsync", ["--version"], { stdio: "ignore" }).status === 0;
    if (!hasSystemRsync) {
      // Minimal CI containers may omit /usr/bin/rsync; provide a hermetic rsync
      // binary on PATH that exercises the exact `-e <rsh>` -> `--server` stdio bridge.
      const binDir = join(workDir, "bin");
      mkdirSync(binDir, { recursive: true });
      const stubRsync = join(binDir, "rsync");
      await writeFileAsync(
        stubRsync,
        `#!${process.execPath}
const { spawn } = require("node:child_process");
const { readFileSync, writeFileSync } = require("node:fs");
const args = process.argv.slice(2);
if (args[0] === "--server") {
  const isSender = args.includes("--sender");
  const targetPath = args[args.length - 1];
  if (isSender) {
    process.stdout.write(readFileSync(targetPath), () => process.exit(0));
  } else {
    const chunks = [];
    process.stdin.on("data", (c) => chunks.push(c));
    process.stdin.on("end", () => {
      writeFileSync(targetPath, Buffer.concat(chunks));
      process.stdout.write("OK\\n", () => process.exit(0));
    });
  }
} else {
  const eIdx = args.indexOf("-e");
  const rsh = args[eIdx + 1];
  const src = args[args.length - 2];
  const dst = args[args.length - 1];
  const isDownload = src.startsWith("okou-remote:");
  const remotePath = (isDownload ? src : dst).slice("okou-remote:".length);
  const rshArgs = isDownload
    ? ["okou-remote", "rsync", "--server", "--sender", "-rlt", ".", remotePath]
    : ["okou-remote", "rsync", "--server", "-rlt", ".", remotePath];
  const child = spawn(rsh, rshArgs, { stdio: ["pipe", "pipe", "inherit"] });
  if (isDownload) {
    const chunks = [];
    child.stdout.on("data", (c) => chunks.push(c));
    child.on("exit", (code) => {
      if (code === 0) writeFileSync(dst, Buffer.concat(chunks));
      process.exit(code ?? 1);
    });
    child.stdin.end();
  } else {
    child.stdout.resume();
    child.stdin.end(readFileSync(src));
    child.on("exit", (code) => process.exit(code ?? 1));
  }
}
`,
        { mode: 0o700 },
      );
      await chmodAsync(stubRsync, 0o700);
      vi.stubEnv("PATH", `${binDir}:${process.env.PATH ?? ""}`);
    }
    await startPair("remote", {
      threadId: "thread-test-1234",
      threadTitle: "Sync test files",
    });
    const srcDir = join(workDir, "src dir");
    const dstDir = join(workDir, "dst dir");
    mkdirSync(srcDir, { recursive: true });
    mkdirSync(dstDir, { recursive: true });

    const localFile = join(srcDir, "my 'note' $1.txt");
    const remoteFile = join(dstDir, "my 'note' $1.txt");
    const downloadedFile = join(srcDir, "downloaded.txt");
    const content =
      "hello rsync over okou pipe!\nline 2 with 'quotes' & $vars\n";
    await writeFileAsync(localFile, content, "utf8");

    // Write a standalone test shim invoking runRemoteRshBridge via tsx/node.
    const rshScript = join(workDir, "test-rsh.mjs");
    await writeFileAsync(
      rshScript,
      `#!/usr/bin/env node
import { createConnection } from "node:net";
const sockPath = process.env.OKOU_REMOTE_RSYNC_SOCK;
const literalPath = process.env.OKOU_REMOTE_LITERAL_PATH;
const reason = process.env.OKOU_REMOTE_RSYNC_REASON;
const args = process.argv.slice(2);
const serverIdx = args.indexOf("--server");
const serverArgs = args.slice(serverIdx);
serverArgs[serverArgs.length - 1] = literalPath;
const sock = createConnection({ path: sockPath, allowHalfOpen: true });
let buf = Buffer.alloc(0);
sock.once("connect", () => sock.write(JSON.stringify({ type: "rsync", args: serverArgs, ...(reason ? { reason } : {}) }) + "\\n"));
const onHeader = (chunk) => {
  buf = Buffer.concat([buf, chunk]);
  const nl = buf.indexOf(10);
  if (nl === -1) return;
  sock.off("data", onHeader);
  const res = JSON.parse(buf.subarray(0, nl).toString("utf8"));
  if (!res.ok) process.exit(1);
  const rest = buf.subarray(nl + 1);
  if (rest.byteLength > 0) process.stdout.write(rest);
  sock.once("end", () => {
    sock.end();
    process.stdout.write("", () => process.exit(0));
  });
  sock.pipe(process.stdout, { end: false });
  process.stdin.pipe(sock);
};
sock.on("data", onHeader);
sock.once("close", (err) => process.exit(err ? 1 : 0));
`,
      { mode: 0o700 },
    );
    await chmodAsync(rshScript, 0o700);

    await runDesktopRemoteRsync({
      connectionId,
      direction: "upload",
      sourcePath: localFile,
      destinationPath: remoteFile,
      reason: "Upload test payload",
      socketPath: daemon?.socketPath,
      rshProgram: rshScript,
    });
    expect(await readFileAsync(remoteFile, "utf8")).toBe(content);

    await runDesktopRemoteRsync({
      connectionId,
      direction: "download",
      sourcePath: remoteFile,
      destinationPath: downloadedFile,
      reason: "Download test payload",
      socketPath: daemon?.socketPath,
      rshProgram: rshScript,
    });
    expect(await readFileAsync(downloadedFile, "utf8")).toBe(content);

    const activityPath = join(workDir, "activity.jsonl");
    await vi.waitFor(
      async () => {
        const lines = (await readFileAsync(activityPath, "utf8"))
          .trim()
          .split("\n")
          .map((line) => {
            return JSON.parse(line) as {
              readonly kind: string;
              readonly status: string;
              readonly reason?: string;
              readonly threadId?: string;
              readonly threadTitle?: string;
              readonly destination?: string;
              readonly source?: string;
            };
          });
        expect(
          lines.some((r) => {
            return (
              r.kind === "upload" &&
              r.status === "succeeded" &&
              r.reason === "Upload test payload" &&
              r.threadId === "thread-test-1234" &&
              r.threadTitle === "Sync test files" &&
              r.destination === remoteFile
            );
          }),
        ).toBe(true);
        expect(
          lines.some((r) => {
            return (
              r.kind === "download" &&
              r.status === "succeeded" &&
              r.reason === "Download test payload" &&
              r.threadId === "thread-test-1234" &&
              r.threadTitle === "Sync test files" &&
              r.source === remoteFile
            );
          }),
        ).toBe(true);
      },
      { timeout: 3_000, interval: 25 },
    );
  });

  it("rejects remote service streams on a forward-mode pipe host", async () => {
    await startPair("forward");
    if (!connection) throw new Error("Expected active connection");
    await expect(
      connection.openStream({
        v: PIPE_PROTOCOL_VERSION,
        port: REMOTE_PIPE_PORT,
        service: "exec",
      }),
    ).rejects.toThrow("Remote services require a remote-mode pipe host");
  });

  it("reads a bounded redacted tail from daemon.log for startup diagnostics", async () => {
    const logPath = join(workDir, "daemon.log");
    const lines: string[] = [];
    for (let i = 1; i <= 25; i += 1) {
      lines.push(`line-${i}`);
    }
    lines.push(
      "connect failed wss://pipe.okou.site/v1/pipes/abc?role=client&sig=secret-token-123&exp=999",
    );
    await writeFileAsync(logPath, `${lines.join("\n")}\n`, "utf8");

    const tail = readDaemonLogTail(logPath);
    expect(tail).not.toContain("line-1\n");
    expect(tail).toContain("line-25");
    expect(tail).toContain("sig=[REDACTED]&exp=999");
    expect(tail).not.toContain("secret-token-123");
  });
});
