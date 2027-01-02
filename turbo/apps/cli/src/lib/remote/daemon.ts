import { getActiveToken } from "../api/config";
import { getBaseUrl } from "../api/core/client-factory";
import { createHash, randomUUID } from "node:crypto";
import type { NodeTunnelService } from "@okouai/api-contracts/contracts/node-tunnel";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import { serveTunnelForward } from "./tunnel-forward";
import {
  MAX_AGENT_RESPONSE_BYTES,
  runAgentAction,
  type AgentAction,
} from "./agent";
import type { RemoteJobStatus } from "./job";
import { spawn } from "node:child_process";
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
import { openCliTunnel, openThreadTunnel, type CliTunnel } from "./tunnel";
import {
  handleTunnelExecRequest,
  handleTunnelRsyncRequest,
} from "./tunnel-daemon";
import {
  deviceDir,
  daemonLockPath,
  daemonLogPath,
  daemonSocketPath,
  ensurePrivateDir,
} from "./paths";

const DAEMON_SERVICES = {
  control: ["svc:exec", "svc:fs", "svc:meta", "svc:resources"],
  "shared-control": ["svc:exec", "svc:fs", "svc:meta"],
  network: ["tcp"],
  fs: ["svc:fs"],
  rsync: ["svc:exec"],
} satisfies Record<string, NodeTunnelService[]>;

// Keep the peer sockets distinct even when a Thread and a device share an ID.
type DaemonService = keyof typeof DAEMON_SERVICES | "thread-exec" | "thread-fs";

function isDaemonService(value: string): value is DaemonService {
  return (
    value === "thread-exec" ||
    value === "thread-fs" ||
    Object.hasOwn(DAEMON_SERVICES, value)
  );
}

const TRANSFER_PROTOCOL = "okou-transfer/1";
export type DaemonRequest =
  | {
      readonly type: "agent";
      readonly service: "control" | "shared-control";
      readonly action: AgentAction;
    }
  | { readonly type: "resources"; readonly reason: string }
  | {
      readonly type: "forward";
      readonly address: string;
      readonly port: number;
      readonly reason: string;
    }
  | { readonly type: "ping" }
  | { readonly type: "transfer"; readonly protocol: string }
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
const DEFAULT_DAEMON_LINE_MAX_BYTES = 256 * 1024;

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
  maxBytes = DEFAULT_DAEMON_LINE_MAX_BYTES,
): Promise<{ readonly line: string; readonly rest: Buffer }> {
  return new Promise((resolve, reject) => {
    let buffered = Buffer.alloc(0);
    const onData = (chunk: Buffer) => {
      buffered = Buffer.concat([buffered, chunk]);
      const newline = buffered.indexOf(0x0a);
      if (newline === -1) {
        if (buffered.byteLength > maxBytes) {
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

export async function daemonKey(id: string, service: DaemonService) {
  const token = await getActiveToken();
  if (!token) throw new Error("Not authenticated");
  return createHash("sha256")
    .update(JSON.stringify([await getBaseUrl(), token, id, service, "v3"]))
    .digest("hex")
    .slice(0, 32);
}

export async function resourceSnapshot(tunnel: CliTunnel, reason: string) {
  const response = await nodeTunnelFetch(tunnel.session, "svc:resources", {
    method: "GET",
    path: "/v1/resources",
    reason,
    ...tunnel.thread,
    signal: AbortSignal.timeout(15000),
  });
  if (response.status !== 200)
    throw new Error(
      "Node resources unavailable (HTTP " + response.status + ").",
    );
  return await response.json();
}

function openFileStream(socket: Socket, tunnel: CliTunnel) {
  if (!tunnel.session.welcome.fsFeatures?.includes("transfer")) {
    throw new Error("This device does not support native file transfers");
  }
  if (!tunnel.session.reserveDirectStream) {
    throw new Error(
      "This tunnel session does not support direct file transfers",
    );
  }
  const reservation = tunnel.session.reserveDirectStream("svc:fs");
  let streamId: number | null = null;
  let completed = false;
  let released = false;
  const received = Buffer.alloc(5);
  let receivedLen = 0;

  const cleanup = () => {
    if (released) return;
    released = true;
    if (!completed && streamId !== null) {
      reservation.cancel(streamId);
    }
    reservation.release();
  };

  socket.on("data", (chunk: Buffer) => {
    if (receivedLen + chunk.length > 5) {
      completed = false;
      socket.destroy();
      return;
    }
    chunk.copy(received, receivedLen);
    receivedLen += chunk.length;
    if (streamId === null && receivedLen >= 4) {
      streamId = received.readUInt32BE(0);
    }
    if (receivedLen === 5) {
      if (received[4] === 1) {
        completed = true;
      } else {
        socket.destroy();
      }
    }
  });
  socket.once("end", () => {
    cleanup();
    socket.end();
  });
  socket.once("error", () => {
    socket.destroy();
  });
  socket.once("close", cleanup);

  if (socket.destroyed || !socket.writable || socket.readableEnded) {
    cleanup();
    socket.destroy();
    return;
  }
  writeLine(socket, {
    ok: true,
    protocol: TRANSFER_PROTOCOL,
    streamSocket: reservation.socketPath,
    openHeader: reservation.openHeader,
    ...tunnel.thread,
  });
  socket.resume();
}

async function listenForForward(
  socket: Socket,
  tunnel: CliTunnel,
  req: Extract<DaemonRequest, { type: "forward" }>,
  log: (message: string) => void,
  draining: AbortSignal,
) {
  const lifetime = new AbortController();
  const stop = () => {
    lifetime.abort();
    socket.destroy();
  };
  socket.once("end", stop);
  socket.once("close", stop);
  socket.once("error", stop);
  const server = await serveTunnelForward(
    tunnel,
    req.port,
    req.address,
    log,
    req.reason,
    lifetime.signal,
  );
  if (lifetime.signal.aborted || socket.destroyed) {
    server.close();
    return;
  }
  // Stop opening new streams, but keep accepted TCP connections until FIN.
  const drain = () => {
    server.close(() => {
      socket.end();
    });
  };
  if (draining.aborted) {
    drain();
    return;
  }
  draining.addEventListener("abort", drain, { once: true });
  lifetime.signal.addEventListener(
    "abort",
    () => {
      draining.removeEventListener("abort", drain);
      server.close();
    },
    { once: true },
  );
  writeLine(socket, { ok: true });
}

export interface RemoteDaemonHandle {
  readonly socketPath: string;
  readonly close: () => Promise<void>;
}

/**
 * Serves local Unix-socket requests for one remote Desktop/Node connection
 * over a persistent session scoped to its transport.
 */
export async function serveRemoteDaemon(
  deviceId: string,
  tunnel: CliTunnel,
  service: DaemonService,
): Promise<RemoteDaemonHandle> {
  const fileTransfer = service === "fs" || service === "thread-fs";
  // Drain bulk transfers on expiry and avoid renewing peer access in the
  // background after a command. Already admitted jobs keep their streams.
  if (fileTransfer || service === "rsync" || service === "thread-exec") {
    tunnel.stopRenewal();
  }
  const log = (message: string) => {
    console.error(`${new Date().toISOString()} okou remote daemon: ${message}`);
  };
  const key = await daemonKey(deviceId, service);
  const dir = deviceDir(key);
  ensurePrivateDir(dir);
  const sockPath = daemonSocketPath(key);
  rmSync(sockPath, { force: true });

  const draining = new AbortController();
  const activeSockets = new Set<Socket>();
  // A detached exec keeps writing its result after its local client leaves.
  const requests = new Set<Promise<void>>();
  const ticketRemaining = () => {
    return tunnel.session.welcome.ticketExp * 1000 - Date.now();
  };
  const server: Server = createServer({ allowHalfOpen: true }, (socket) => {
    activeSockets.add(socket);
    socket.once("close", () => {
      activeSockets.delete(socket);
    });
    const request = parseFirstLine(socket)
      .then(async ({ line, rest }) => {
        let req: DaemonRequest;
        try {
          req = JSON.parse(line) as DaemonRequest;
        } catch {
          writeLine(socket, { ok: false, error: "Malformed daemon request" });
          socket.end();
          return;
        }
        // A queued client can reach this point before the expiry timer fires.
        if (draining.signal.aborted || ticketRemaining() <= 0) {
          drain();
          const message = "Tunnel ticket expired";
          writeLine(
            socket,
            req.type === "exec"
              ? { type: "error", message }
              : { ok: false, error: message },
          );
          socket.end();
          return;
        }
        if (req.type === "ping") {
          writeLine(socket, { ok: true });
          socket.end();
          return;
        }
        if (fileTransfer) {
          if (
            req.type !== "transfer" ||
            req.protocol !== TRANSFER_PROTOCOL ||
            rest.length > 0
          ) {
            throw new Error("Expected a compatible file transfer helper");
          }
          openFileStream(socket, tunnel);
          return;
        }
        if (service === "rsync") {
          if (req.type !== "rsync")
            throw new Error("Expected an rsync request");
          await handleTunnelRsyncRequest(tunnel, req, socket, rest, log);
          return;
        }
        if (service === "network") {
          if (req.type !== "forward" || req.address === "svc:agent") {
            socket.destroy();
            return;
          }
          await listenForForward(socket, tunnel, req, log, draining.signal);
          return;
        }
        if (req.type === "agent" && req.service === service) {
          const controller = new AbortController();
          const stop = () => {
            controller.abort();
          };
          socket.once("end", stop);
          socket.once("close", stop);
          socket.once("error", stop);
          const snapshot = await runAgentAction(
            tunnel,
            req.action,
            controller.signal,
          );
          writeLine(socket, { ok: true, snapshot });
          socket.end();
          return;
        }
        if (req.type === "resources" && service === "control") {
          writeLine(socket, {
            ok: true,
            snapshot: await resourceSnapshot(tunnel, req.reason),
          });
          socket.end();
          return;
        }
        if (req.type === "exec") {
          await handleTunnelExecRequest(
            tunnel,
            deviceId,
            req,
            socket,
            randomUUID,
          );
          return;
        }
        writeLine(socket, { ok: false, error: "Unknown daemon request" });
        socket.end();
      })
      .catch((err: unknown) => {
        writeLine(socket, {
          ok: false,
          error: err instanceof Error ? err.message : "Daemon request failed",
        });
        socket.end();
      });
    requests.add(request);
    const finished = () => {
      requests.delete(request);
    };
    void request.then(finished, finished);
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

  let expiry: ReturnType<typeof setTimeout> | undefined;
  let closing: Promise<void> | undefined;
  function stopListening() {
    if (closing) return closing;
    clearTimeout(expiry);
    // Node unlinks the Unix socket when close starts. A new daemon may
    // already own the same path by the time the last old request finishes.
    const idle = new Promise<void>((resolve) => {
      server.close(() => {
        resolve();
      });
    });
    const finished = draining.signal.aborted
      ? Promise.allSettled([idle, ...requests])
      : idle;
    closing = finished.then(() => {
      tunnel.close("Remote daemon stopped");
    });
    return closing;
  }
  function drain() {
    if (closing) return;
    tunnel.stopRenewal();
    draining.abort();
    void stopListening().catch(() => {
      log("Could not close expired V3 tunnel");
    });
  }
  function watchExpiry() {
    // Only a successful reauth updates the node-confirmed expiry.
    const remaining = ticketRemaining();
    if (remaining <= 0) {
      drain();
      return;
    }
    expiry = setTimeout(watchExpiry, remaining);
    expiry.unref();
  }
  watchExpiry();

  const close = () => {
    for (const sock of activeSockets) {
      sock.destroy();
    }
    activeSockets.clear();
    return stopListening();
  };

  tunnel.session.closed
    .then(() => {
      return close();
    })
    .catch(() => {});

  return { socketPath: sockPath, close };
}

/** Runs the long-lived daemon process for `okou remote __daemon <device-id>`. */
export async function runRemoteDaemonProcess(
  deviceId: string,
  service: string,
): Promise<void> {
  const log = (message: string) => {
    console.error(`${new Date().toISOString()} okou remote daemon: ${message}`);
  };

  if (!isDaemonService(service)) throw new Error("Invalid daemon service");
  const tunnel =
    service === "thread-exec" || service === "thread-fs"
      ? await openThreadTunnel(
          deviceId,
          service === "thread-exec" ? "svc:exec" : "svc:fs",
        )
      : await openCliTunnel({
          deviceId,
          service: service === "network" ? "network" : "control",
          services: DAEMON_SERVICES[service],
          log,
        });
  const handle = await serveRemoteDaemon(deviceId, tunnel, service);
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

function daemonEntryArgs(deviceId: string, service: DaemonService): string[] {
  const entry = process.argv[1];
  if (!entry) {
    throw new Error("Cannot locate okou CLI entrypoint to spawn remote daemon");
  }
  return [entry, "remote", "__daemon", deviceId, service];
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
 * Ensures a detached V3 daemon is running for `deviceId` and
 * returns its Unix socket path. Safe to call concurrently from multiple commands.
 */
export async function ensureRemoteDaemon(
  deviceId: string,
  service: DaemonService,
): Promise<string> {
  const key = await daemonKey(deviceId, service);
  const sockPath = daemonSocketPath(key);
  if (await pingDaemon(sockPath)) {
    return sockPath;
  }

  const dir = deviceDir(key);
  ensurePrivateDir(dir);
  const lockPath = daemonLockPath(key);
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

      const logFd = openSync(daemonLogPath(key), "a", 0o600);
      let child: ReturnType<typeof spawn>;
      try {
        child = spawn(process.execPath, daemonEntryArgs(deviceId, service), {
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
              daemonLogPath(key),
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
      `Timed out waiting for remote daemon on connection ${deviceId}.`,
      daemonLogPath(key),
    ),
  );
}

export async function requestDaemon(
  id: string,
  req: Extract<DaemonRequest, { type: "resources" | "forward" | "agent" }>,
  onReady?: () => void,
): Promise<unknown> {
  const path = await ensureRemoteDaemon(
    id,
    req.type === "agent"
      ? req.service
      : req.type === "resources"
        ? "control"
        : "network",
  );
  const socket = createConnection({ path });
  const stop = () => {
    socket.destroy();
  };
  process.once("SIGINT", stop);
  process.once("SIGTERM", stop);
  try {
    socket.write(JSON.stringify(req) + "\n");
    const { line } = await parseFirstLine(
      socket,
      req.type === "agent" ? MAX_AGENT_RESPONSE_BYTES : undefined,
    );
    const reply = JSON.parse(line) as {
      ok: boolean;
      error?: string;
      snapshot?: unknown;
    };
    if (!reply.ok) throw new Error(reply.error ?? "Daemon request refused");
    if (req.type !== "forward") return reply.snapshot;
    onReady?.();
    await new Promise<void>((resolve, reject) => {
      socket.once("error", reject);
      socket.once("close", () => {
        resolve();
      });
      if (socket.destroyed) resolve();
    });
    return;
  } finally {
    process.off("SIGINT", stop);
    process.off("SIGTERM", stop);
    socket.destroy();
  }
}
