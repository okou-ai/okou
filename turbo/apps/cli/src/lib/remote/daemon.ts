import type { RemoteJobStatus } from "./job";
import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import {
  chmodSync,
  closeSync,
  existsSync,
  openSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import {
  createConnection,
  createServer,
  type Server,
  type Socket,
} from "node:net";
import { setTimeout as delay } from "node:timers/promises";
import { openCliTunnel, type CliTunnel } from "./tunnel";
import {
  handleTunnelExecRequest,
  handleTunnelRsyncRequest,
} from "./tunnel-daemon";
import {
  connectionDir,
  daemonLockPath,
  daemonLogPath,
  daemonSocketPath,
  ensurePrivateDir,
} from "./paths";

export type DaemonRequest =
  | { readonly type: "ping" }
  | {
      readonly type: "exec";
      readonly jobId?: string;
      readonly command: string;
      readonly cwd?: string;
      readonly reason?: string;
      readonly maxTransferBytes: number;
      readonly previewBytes?: number;
      readonly outFile?: string;
    }
  | {
      readonly type: "rsync";
      readonly args: readonly string[];
      readonly reason?: string;
    };

export type DaemonExecEvent =
  | {
      readonly type: "created";
      readonly jobId: string;
      readonly dir: string;
      readonly stdoutPath: string;
      readonly stderrPath: string;
      readonly statusPath: string;
    }
  | { readonly type: "started"; readonly pid: number }
  | {
      readonly type: "data";
      readonly stream: "stdout" | "stderr";
      readonly base64: string;
    }
  | {
      readonly type: "truncated";
      readonly stream: "stdout" | "stderr";
      readonly bytesSent: number;
      readonly remotePath: string;
    }
  | {
      readonly type: "exited";
      readonly status: RemoteJobStatus;
    }
  | {
      readonly type: "error";
      readonly message: string;
    };

const DAEMON_START_TIMEOUT_MS = 95_000;
const DAEMON_POLL_INTERVAL_MS = 50;

function writeLine(socket: Socket | null, payload: unknown): void {
  if (!socket || socket.destroyed || !socket.writable) return;
  try {
    socket.write(`${JSON.stringify(payload)}\n`);
  } catch {
    // Client detached early; background streaming continues to disk.
  }
}

function parseFirstLine(
  socket: Socket,
): Promise<{ readonly line: string; readonly rest: Buffer }> {
  return new Promise((resolve, reject) => {
    let buffered = Buffer.alloc(0);
    const onData = (chunk: Buffer) => {
      buffered = Buffer.concat([buffered, chunk]);
      const newline = buffered.indexOf(0x0a);
      if (newline === -1) {
        if (buffered.byteLength > 256 * 1024) {
          cleanup();
          reject(new Error("Daemon request header too large"));
        }
        return;
      }
      cleanup();
      const line = buffered.subarray(0, newline).toString("utf8").trim();
      const rest = buffered.subarray(newline + 1);
      resolve({ line, rest });
    };
    const onEnd = () => {
      cleanup();
      reject(new Error("Connection closed before request header"));
    };
    const onError = (error: Error) => {
      cleanup();
      reject(error);
    };
    const cleanup = () => {
      socket.off("data", onData);
      socket.off("end", onEnd);
      socket.off("error", onError);
    };
    socket.on("data", onData);
    socket.once("end", onEnd);
    socket.once("error", onError);
  });
}

export interface RemoteDaemonHandle {
  readonly socketPath: string;
  readonly close: () => Promise<void>;
}

/**
 * Serves local Unix-socket requests for one remote Desktop/Node connection
 * over a shared persistent Yamux session.
 */
export async function serveRemoteDaemon(
  connectionId: string,
  tunnel: CliTunnel,
): Promise<RemoteDaemonHandle> {
  const log = (message: string) => {
    console.error(`${new Date().toISOString()} okou remote daemon: ${message}`);
  };
  const dir = connectionDir(connectionId);
  ensurePrivateDir(dir);
  const sockPath = daemonSocketPath(connectionId);
  rmSync(sockPath, { force: true });

  const activeSockets = new Set<Socket>();
  const server: Server = createServer({ allowHalfOpen: true }, (socket) => {
    activeSockets.add(socket);
    socket.once("close", () => {
      activeSockets.delete(socket);
    });
    void parseFirstLine(socket)
      .then(async ({ line, rest }) => {
        let req: DaemonRequest;
        try {
          req = JSON.parse(line) as DaemonRequest;
        } catch {
          writeLine(socket, { ok: false, error: "Malformed daemon request" });
          socket.end();
          return;
        }
        if (req.type === "ping") {
          writeLine(socket, { ok: true });
          socket.end();
          return;
        }
        if (req.type === "exec") {
          await handleTunnelExecRequest(
            tunnel,
            connectionId,
            req,
            socket,
            randomUUID,
          );
          return;
        }
        if (req.type === "rsync") {
          // Keep the transfer independent of the command-only pipe. Revoking
          // file access must not tear down unrelated commands on this host.
          const transfer = tunnel.managed
            ? await openCliTunnel({
                connectionId,
                services: ["svc:exec", "svc:fs"],
                log,
              })
            : tunnel;
          try {
            await handleTunnelRsyncRequest(transfer, req, socket, rest, log);
          } finally {
            if (transfer !== tunnel) transfer.close("Transfer ended");
          }
          return;
        }
        writeLine(socket, { ok: false, error: "Unknown daemon request" });
        socket.end();
      })
      .catch(() => {
        socket.destroy();
      });
  });

  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(sockPath, () => {
      server.off("error", reject);
      try {
        chmodSync(sockPath, 0o600);
      } catch {
        // Ignore platform chmod limitations on sockets.
      }
      resolve();
    });
  });

  let closed = false;
  const close = async () => {
    if (closed) return;
    closed = true;
    for (const sock of activeSockets) {
      sock.destroy();
    }
    activeSockets.clear();
    await new Promise<void>((resolve) => {
      server.close(() => {
        resolve();
      });
    });
    rmSync(sockPath, { force: true });
    tunnel.close("Remote daemon stopped");
  };

  tunnel.session.closed
    .then(() => {
      return close();
    })
    .catch(() => {});

  return { socketPath: sockPath, close };
}

/** Runs the long-lived daemon process for `okou remote __daemon <connection-id>`. */
export async function runRemoteDaemonProcess(
  connectionId: string,
): Promise<void> {
  const log = (message: string) => {
    console.error(`${new Date().toISOString()} okou remote daemon: ${message}`);
  };
  const tunnel = await openCliTunnel({
    connectionId,
    services: ["svc:exec"],
    log,
  });
  const handle = await serveRemoteDaemon(connectionId, tunnel);
  const stopTunnel = () => {
    tunnel.close("Remote daemon terminated");
  };
  process.once("SIGINT", stopTunnel);
  process.once("SIGTERM", stopTunnel);
  try {
    const reason = await tunnel.session.closed;
    log(`device tunnel closed: ${reason}`);
  } finally {
    process.off("SIGINT", stopTunnel);
    process.off("SIGTERM", stopTunnel);
    await handle.close();
  }
}
export async function pingDaemon(sockPath: string): Promise<boolean> {
  if (!existsSync(sockPath)) return false;
  return new Promise<boolean>((resolve) => {
    const socket = createConnection({ path: sockPath });
    const timer = setTimeout(() => {
      socket.destroy();
      resolve(false);
    }, 1_000);
    let data = "";
    socket.once("connect", () => {
      socket.write(`${JSON.stringify({ type: "ping" })}\n`);
    });
    socket.on("data", (chunk) => {
      data += chunk.toString("utf8");
      if (data.includes("\n")) {
        clearTimeout(timer);
        socket.destroy();
        resolve(data.includes('"ok":true'));
      }
    });
    socket.once("error", () => {
      clearTimeout(timer);
      socket.destroy();
      resolve(false);
    });
    socket.once("close", () => {
      clearTimeout(timer);
      resolve(false);
    });
  });
}

function daemonEntryArgs(connectionId: string): string[] {
  const entry = process.argv[1];
  if (!entry) {
    throw new Error("Cannot locate okou CLI entrypoint to spawn remote daemon");
  }
  return [entry, "remote", "__daemon", connectionId];
}

function isProcessAlive(pid: number): boolean {
  try {
    process.kill(pid, 0);
    return true;
  } catch {
    return false;
  }
}

function tryAcquireStartupLock(lockPath: string): boolean {
  for (let attempt = 0; attempt < 2; attempt += 1) {
    try {
      const fd = openSync(lockPath, "wx", 0o600);
      try {
        writeFileSync(fd, `${process.pid}\n`);
      } finally {
        closeSync(fd);
      }
      return true;
    } catch {
      try {
        const holderPid = Number(readFileSync(lockPath, "utf8").trim());
        if (
          Number.isInteger(holderPid) &&
          holderPid > 0 &&
          !isProcessAlive(holderPid)
        ) {
          rmSync(lockPath, { force: true });
          continue;
        }
      } catch {
        // Lock removed concurrently; retry once.
        continue;
      }
      return false;
    }
  }
  return false;
}

const MAX_LOG_TAIL_BYTES = 4096;
const MAX_LOG_TAIL_LINES = 20;

/** Reads a bounded, credential-redacted tail of `daemon.log` for startup errors. */
export function readDaemonLogTail(logPath: string): string {
  try {
    if (!existsSync(logPath)) return "";
    const content = readFileSync(logPath, "utf8");
    const bounded =
      content.length > MAX_LOG_TAIL_BYTES
        ? content.slice(content.length - MAX_LOG_TAIL_BYTES)
        : content;
    const lines = bounded
      .split(/\r?\n/u)
      .map((line) => {
        return line.trimEnd();
      })
      .filter((line) => {
        return line.length > 0;
      })
      .slice(-MAX_LOG_TAIL_LINES)
      .map((line) => {
        return line.replace(/([?&]sig=)[^&\s"']+/gu, "$1[REDACTED]");
      });
    return lines.join("\n");
  } catch {
    return "";
  }
}

function formatDaemonStartupError(
  baseMessage: string,
  logPath: string,
): string {
  const tail = readDaemonLogTail(logPath);
  if (!tail) {
    return `${baseMessage} See ${logPath} for details.`;
  }
  return `${baseMessage} See ${logPath} for details.\n--- daemon.log (tail) ---\n${tail}`;
}

/**
 * Ensures a detached sandbox relay daemon is running for `connectionId` and
 * returns its Unix socket path. Safe to call concurrently from multiple commands.
 */
export async function ensureRemoteDaemon(
  connectionId: string,
): Promise<string> {
  const sockPath = daemonSocketPath(connectionId);
  if (await pingDaemon(sockPath)) {
    return sockPath;
  }

  const dir = connectionDir(connectionId);
  ensurePrivateDir(dir);
  const lockPath = daemonLockPath(connectionId);
  const deadline = Date.now() + DAEMON_START_TIMEOUT_MS;

  while (Date.now() < deadline) {
    if (await pingDaemon(sockPath)) {
      return sockPath;
    }
    if (!tryAcquireStartupLock(lockPath)) {
      await delay(DAEMON_POLL_INTERVAL_MS);
      continue;
    }
    try {
      if (await pingDaemon(sockPath)) {
        return sockPath;
      }
      rmSync(sockPath, { force: true });

      const logFd = openSync(daemonLogPath(connectionId), "a", 0o600);
      let child: ReturnType<typeof spawn>;
      try {
        child = spawn(process.execPath, daemonEntryArgs(connectionId), {
          detached: true,
          stdio: ["ignore", logFd, logFd],
          env: process.env,
        });
      } finally {
        closeSync(logFd);
      }
      let earlyExitCode: number | null = null;
      let spawnError: Error | null = null;
      child.once("error", (err) => {
        spawnError = err;
      });
      child.once("exit", (code) => {
        earlyExitCode = code ?? 1;
      });
      child.unref();

      while (Date.now() < deadline) {
        if (spawnError) {
          throw spawnError;
        }
        if (earlyExitCode !== null) {
          throw new Error(
            formatDaemonStartupError(
              `Remote daemon exited during startup (code ${earlyExitCode}).`,
              daemonLogPath(connectionId),
            ),
          );
        }
        if (await pingDaemon(sockPath)) {
          return sockPath;
        }
        await delay(DAEMON_POLL_INTERVAL_MS);
      }
    } finally {
      rmSync(lockPath, { force: true });
    }
  }
  throw new Error(
    formatDaemonStartupError(
      `Timed out waiting for remote daemon on connection ${connectionId}.`,
      daemonLogPath(connectionId),
    ),
  );
}
