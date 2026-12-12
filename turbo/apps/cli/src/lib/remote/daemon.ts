import { spawn } from "node:child_process";
import { randomUUID } from "node:crypto";
import {
  appendFileSync,
  chmodSync,
  closeSync,
  copyFileSync,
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
import { createDesktopShellPipeGrant } from "../api/domains/computer-use";
import type { PipeThreadMetadata } from "../pipe/client";
import type { PipeConnection, PipeStream } from "../pipe/connection";
import { PIPE_PROTOCOL_VERSION } from "../pipe/frames";
import {
  EXEC_MSG,
  ExecMessageDecoder,
  REMOTE_PIPE_PORT,
  decodeExecJson,
  type RemoteExecError,
  type RemoteExecExited,
  type RemoteExecRequest,
  type RemoteExecStarted,
  type RemoteExecTruncated,
  type RemoteJobStatus,
} from "../pipe/remote-protocol";
import { deliverTo, pumpToStream } from "../pipe/streams";
import { connectGrantPipe } from "../../commands/pipe/wake";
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
  jobFilePaths,
  writeJobStatus,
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

async function handleExecRequest(
  connection: PipeConnection,
  connectionId: string,
  req: Extract<DaemonRequest, { readonly type: "exec" }>,
  socket: Socket,
  thread?: PipeThreadMetadata,
): Promise<void> {
  const jobId = req.jobId ?? randomUUID();
  const paths = jobFilePaths(connectionId, jobId);
  ensurePrivateDir(paths.dir);
  writeFileSync(paths.stdout, "", { mode: 0o600 });
  writeFileSync(paths.stderr, "", { mode: 0o600 });

  let status: RemoteJobStatus = {
    jobId,
    connectionId,
    pid: null,
    state: "running",
    exitCode: null,
    signal: null,
    stdoutBytes: 0,
    stderrBytes: 0,
    stdoutTruncatedRemote: false,
    stderrTruncatedRemote: false,
    remoteStdoutPath: null,
    remoteStderrPath: null,
    startedAt: new Date().toISOString(),
    finishedAt: null,
    error: null,
  };
  writeJobStatus(paths.status, status);

  let clientSocket: Socket | null = socket;
  const detachClient = () => {
    clientSocket = null;
  };
  socket.once("close", detachClient);
  socket.once("error", detachClient);

  writeLine(clientSocket, {
    type: "created",
    jobId,
    dir: paths.dir,
    stdoutPath: paths.stdout,
    stderrPath: paths.stderr,
    statusPath: paths.status,
  } satisfies DaemonExecEvent);

  let stream: PipeStream;
  try {
    stream = await connection.openStream({
      v: PIPE_PROTOCOL_VERSION,
      port: REMOTE_PIPE_PORT,
      service: "exec",
    });
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    status = {
      ...status,
      state: "failed",
      finishedAt: new Date().toISOString(),
      error: message,
    };
    writeJobStatus(paths.status, status);
    writeLine(clientSocket, {
      type: "error",
      message,
    } satisfies DaemonExecEvent);
    clientSocket?.end();
    return;
  }

  const decoder = new ExecMessageDecoder();
  let terminal = false;

  const failJob = (message: string) => {
    if (terminal) return;
    terminal = true;
    status = {
      ...status,
      state: "failed",
      finishedAt: new Date().toISOString(),
      error: message,
    };
    writeJobStatus(paths.status, status);
    writeLine(clientSocket, {
      type: "error",
      message,
    } satisfies DaemonExecEvent);
    clientSocket?.end();
  };

  stream.handlers = {
    onData: (chunk) => {
      try {
        const messages = decoder.push(chunk);
        for (const message of messages) {
          switch (message.tag) {
            case EXEC_MSG.STARTED: {
              const started = decodeExecJson<RemoteExecStarted>(
                message.payload,
              );
              status = {
                ...status,
                pid: started.pid,
              };
              writeJobStatus(paths.status, status);
              writeLine(clientSocket, {
                type: "started",
                pid: started.pid,
              } satisfies DaemonExecEvent);
              break;
            }
            case EXEC_MSG.STDOUT: {
              appendFileSync(paths.stdout, message.payload);
              status = {
                ...status,
                stdoutBytes: status.stdoutBytes + message.payload.byteLength,
              };
              writeLine(clientSocket, {
                type: "data",
                stream: "stdout",
                base64: Buffer.from(message.payload).toString("base64"),
              } satisfies DaemonExecEvent);
              break;
            }
            case EXEC_MSG.STDERR: {
              appendFileSync(paths.stderr, message.payload);
              status = {
                ...status,
                stderrBytes: status.stderrBytes + message.payload.byteLength,
              };
              writeLine(clientSocket, {
                type: "data",
                stream: "stderr",
                base64: Buffer.from(message.payload).toString("base64"),
              } satisfies DaemonExecEvent);
              break;
            }
            case EXEC_MSG.TRUNCATED: {
              const truncated = decodeExecJson<RemoteExecTruncated>(
                message.payload,
              );
              status = {
                ...status,
                ...(truncated.stream === "stdout"
                  ? {
                      stdoutTruncatedRemote: true,
                      remoteStdoutPath: truncated.remotePath,
                    }
                  : {
                      stderrTruncatedRemote: true,
                      remoteStderrPath: truncated.remotePath,
                    }),
              };
              writeJobStatus(paths.status, status);
              writeLine(clientSocket, {
                type: "truncated",
                stream: truncated.stream,
                bytesSent: truncated.bytesSent,
                remotePath: truncated.remotePath,
              } satisfies DaemonExecEvent);
              break;
            }
            case EXEC_MSG.EXITED: {
              const exited = decodeExecJson<RemoteExecExited>(message.payload);
              terminal = true;
              if (req.outFile) {
                copyFileSync(paths.stdout, req.outFile);
              }
              status = {
                ...status,
                state: "exited",
                exitCode: exited.exitCode,
                signal: exited.signal,
                stdoutBytes: exited.stdoutBytes,
                stderrBytes: exited.stderrBytes,
                stdoutTruncatedRemote: exited.stdoutTruncated,
                stderrTruncatedRemote: exited.stderrTruncated,
                remoteStdoutPath: exited.remoteStdoutPath,
                remoteStderrPath: exited.remoteStderrPath,
                finishedAt: new Date().toISOString(),
              };
              writeJobStatus(paths.status, status);
              writeLine(clientSocket, {
                type: "exited",
                status,
              } satisfies DaemonExecEvent);
              clientSocket?.end();
              break;
            }
            case EXEC_MSG.ERROR: {
              const err = decodeExecJson<RemoteExecError>(message.payload);
              failJob(err.message);
              break;
            }
          }
        }
      } catch (error) {
        const message = error instanceof Error ? error.message : String(error);
        failJob(`Invalid exec stream frame: ${message}`);
        stream.reset(message);
      } finally {
        stream.consumed(chunk.byteLength);
      }
    },
    onEnd: () => {
      if (!terminal) {
        failJob("Remote exec stream ended before exit status");
      }
    },
    onReset: (message) => {
      failJob(message);
    },
  };

  const wireReq: RemoteExecRequest = {
    jobId,
    command: req.command,
    ...(req.cwd !== undefined ? { cwd: req.cwd } : {}),
    ...(req.reason !== undefined ? { reason: req.reason } : {}),
    ...(thread?.threadId !== undefined ? { threadId: thread.threadId } : {}),
    ...(thread?.threadTitle !== undefined
      ? { threadTitle: thread.threadTitle }
      : {}),
    maxTransferBytes: req.maxTransferBytes,
  };
  try {
    await stream.write(
      new TextEncoder().encode(`${JSON.stringify(wireReq)}\n`),
    );
    stream.end();
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    failJob(message);
  }
}

async function handleRsyncRequest(
  connection: PipeConnection,
  req: Extract<DaemonRequest, { readonly type: "rsync" }>,
  socket: Socket,
  initialRest: Buffer,
  thread?: PipeThreadMetadata,
): Promise<void> {
  socket.pause();
  let stream: PipeStream;
  try {
    stream = await connection.openStream({
      v: PIPE_PROTOCOL_VERSION,
      port: REMOTE_PIPE_PORT,
      service: "rsync",
      args: req.args,
      ...(req.reason !== undefined ? { reason: req.reason } : {}),
      ...(thread?.threadId !== undefined ? { threadId: thread.threadId } : {}),
      ...(thread?.threadTitle !== undefined
        ? { threadTitle: thread.threadTitle }
        : {}),
    });
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    writeLine(socket, { ok: false, error: message });
    socket.end();
    return;
  }

  stream.handlers = {
    onData: deliverTo(socket, stream),
    onEnd: () => {
      socket.end();
    },
    onReset: () => {
      socket.destroy();
    },
  };

  socket.on("error", (error) => {
    stream.reset(`Local rsync bridge error: ${error.message}`);
  });

  writeLine(socket, { ok: true });
  if (initialRest.byteLength > 0) {
    try {
      await stream.write(initialRest);
    } catch {
      socket.destroy();
      return;
    }
  }
  void pumpToStream(socket, stream).catch((error: unknown) => {
    const message = error instanceof Error ? error.message : String(error);
    stream.reset(`Local rsync bridge closed: ${message}`);
  });
}

export interface RemoteDaemonHandle {
  readonly socketPath: string;
  readonly close: () => Promise<void>;
}

/**
 * Serves local Unix-socket requests for one remote Desktop/Gateway connection
 * over a shared persistent `PipeConnection`.
 */
export async function serveRemoteDaemon(
  connectionId: string,
  transport: PipeConnection | CliTunnel,
  thread?: PipeThreadMetadata,
): Promise<RemoteDaemonHandle> {
  const connection = "session" in transport ? null : transport;
  const tunnel = "session" in transport ? transport : null;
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
          if (tunnel) {
            await handleTunnelExecRequest(
              tunnel,
              connectionId,
              req,
              socket,
              randomUUID,
            );
            return;
          }
          // N2: remove — legacy `remote` mode; gates: domains/node-tunnel.ts.
          if (connection) {
            await handleExecRequest(
              connection,
              connectionId,
              req,
              socket,
              thread,
            );
          }
          return;
        }
        if (req.type === "rsync") {
          if (tunnel) {
            await handleTunnelRsyncRequest(tunnel, req, socket, rest, log);
            return;
          }
          // N2: remove — legacy `remote` mode; gates: domains/node-tunnel.ts.
          if (connection) {
            await handleRsyncRequest(connection, req, socket, rest, thread);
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
    if (tunnel) {
      tunnel.close("Remote daemon stopped");
    } else if (connection && !connection.closed) {
      connection.close("Remote daemon stopped");
    }
  };

  (tunnel ? tunnel.session.closed : (connection?.waitForClose() ?? null))
    ?.then(() => {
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
  if (tunnel) {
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
    return;
  }
  // N2: remove — legacy `remote` mode; gates: domains/node-tunnel.ts.
  const grant = await createDesktopShellPipeGrant({
    hostId: connectionId,
    port: REMOTE_PIPE_PORT,
    mode: "remote",
  });
  const connection = await connectGrantPipe({
    connectionId,
    grant,
    mode: "remote",
    log,
  });
  const handle = await serveRemoteDaemon(connectionId, connection, {
    threadId: grant.threadId,
    threadTitle: grant.threadTitle,
  });
  const stop = () => {
    connection.close("Remote daemon terminated");
  };
  process.once("SIGINT", stop);
  process.once("SIGTERM", stop);
  try {
    await connection.waitForClose();
  } finally {
    process.off("SIGINT", stop);
    process.off("SIGTERM", stop);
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
