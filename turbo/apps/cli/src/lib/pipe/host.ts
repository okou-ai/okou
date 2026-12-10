import { randomUUID } from "node:crypto";
import { connect, type Socket } from "node:net";
import { appendPipeActivityRecord } from "./activity-log";
import { isAllowedPipeRelayUrl } from "./client";
import {
  PipeConnection,
  type PipeConnectionOptions,
  type PipeStream,
} from "./connection";
import {
  PIPE_PAIR_TIMEOUT_MS,
  PIPE_PROTOCOL_VERSION,
  type OpenRequest,
} from "./frames";
import { serveExecStream, serveRsyncStream } from "./remote-host";
import { deliverTo, pumpToStream } from "./streams";

export type PipeHostMode = "forward" | "remote";

type Log = (message: string) => void;

async function connectLoopback(port: number): Promise<Socket> {
  // Development servers bind IPv4 or IPv6 loopback; try both. Only loopback
  // targets are reachable, so the pipe never becomes a LAN pivot.
  let lastError: Error | null = null;
  for (const host of ["127.0.0.1", "::1"]) {
    try {
      return await new Promise<Socket>((resolve, reject) => {
        // Half-close is forwarded as END, so keep each direction open until
        // its own side ends.
        const socket = connect({ host, port, allowHalfOpen: true });
        socket.once("connect", () => {
          socket.off("error", reject);
          resolve(socket);
        });
        socket.once("error", reject);
      });
    } catch (error) {
      lastError = error instanceof Error ? error : new Error(String(error));
    }
  }
  throw lastError ?? new Error(`Could not connect to localhost:${port}`);
}

function startTcp(
  connection: PipeConnection,
  stream: PipeStream,
  port: number,
  log: Log,
): void {
  connectLoopback(port).then(
    (socket) => {
      if (stream.closed) {
        // The client gave up while the local connection was being made.
        socket.destroy();
        return;
      }
      log(`stream ${stream.id}: localhost:${port}`);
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
        stream.reset(`localhost:${port} failed: ${error.message}`);
      });
      connection.accept(stream);
      void pumpToStream(socket, stream).catch((error: unknown) => {
        const message = error instanceof Error ? error.message : String(error);
        stream.reset(`localhost:${port} closed: ${message}`);
      });
    },
    (error: unknown) => {
      const message = error instanceof Error ? error.message : String(error);
      stream.reset(`Could not connect to localhost:${port}: ${message}`);
    },
  );
}

function parseAllowedPort(rawUrl: string): number {
  const parsed = new URL(rawUrl);
  const rawPort = parsed.searchParams.get("port");
  if (!rawPort || !/^[1-9]\d{0,4}$/.test(rawPort)) {
    throw new Error("Pipe URL is missing a valid authorized port");
  }
  const port = Number(rawPort);
  if (!Number.isInteger(port) || port < 1 || port > 65_535) {
    throw new Error("Pipe URL is missing a valid authorized port");
  }
  return port;
}

export function serveOpenRequest(
  connection: PipeConnection,
  stream: PipeStream,
  request: OpenRequest | null,
  log: Log,
  allowedPort?: number,
  mode: PipeHostMode = "forward",
  activityLogPath?: string,
  onForwardMeta?: (meta: {
    readonly reason?: string;
    readonly threadId?: string;
    readonly threadTitle?: string;
  }) => void,
): void {
  if (!request || request.v !== PIPE_PROTOCOL_VERSION) {
    stream.reset("Unsupported okou pipe request");
    return;
  }
  if (mode === "remote") {
    if (request.service === "exec") {
      serveExecStream(connection, stream, log, activityLogPath);
      return;
    }
    if (request.service === "rsync") {
      serveRsyncStream(
        connection,
        stream,
        request.args,
        log,
        activityLogPath,
        request.reason,
        request.threadId,
        request.threadTitle,
      );
      return;
    }
    stream.reset("Unsupported remote service request");
    return;
  }
  if (request.service !== undefined) {
    stream.reset("Remote services require a remote-mode pipe host");
    return;
  }
  if (allowedPort !== undefined && request.port !== allowedPort) {
    stream.reset("Port not authorized by pipe grant");
    return;
  }
  if (request.reason || request.threadId || request.threadTitle) {
    onForwardMeta?.({
      reason: request.reason,
      threadId: request.threadId,
      threadTitle: request.threadTitle,
    });
  }
  startTcp(connection, stream, request.port, log);
}

export interface RunPipeHostOptions extends PipeConnectionOptions {
  readonly mode?: PipeHostMode;
  readonly activityLogPath?: string;
}

/** Serves one pipe as the host until either side closes it. */
export async function runPipeHost(
  url: string,
  log: Log,
  options: RunPipeHostOptions = {},
): Promise<string> {
  if (!isAllowedPipeRelayUrl(url)) {
    throw new Error(
      "Pipe relay URL must use wss:// (or loopback plain WebSocket)",
    );
  }
  const mode = options.mode ?? "forward";
  const allowedPort = parseAllowedPort(url);
  const connection = await PipeConnection.open(url, "host", {
    ...options,
    log,
  });
  let forwardActivityId: string | null = null;
  let forwardStartedAt = "";
  let forwardReason: string | undefined;
  let forwardThreadId: string | undefined;
  let forwardThreadTitle: string | undefined;

  connection.onOpenRequest = (stream, request) => {
    serveOpenRequest(
      connection,
      stream,
      request,
      log,
      allowedPort,
      mode,
      options.activityLogPath,
      (meta) => {
        if (!forwardActivityId) return;
        let updated = false;
        if (!forwardReason && meta.reason) {
          forwardReason = meta.reason;
          updated = true;
        }
        if (!forwardThreadId && meta.threadId) {
          forwardThreadId = meta.threadId;
          updated = true;
        }
        if (!forwardThreadTitle && meta.threadTitle) {
          forwardThreadTitle = meta.threadTitle;
          updated = true;
        }
        if (!updated) return;
        appendPipeActivityRecord(
          {
            id: forwardActivityId,
            kind: "pipe",
            status: "running",
            ...(forwardReason ? { reason: forwardReason } : {}),
            ...(forwardThreadId ? { threadId: forwardThreadId } : {}),
            ...(forwardThreadTitle ? { threadTitle: forwardThreadTitle } : {}),
            host: "localhost",
            port: allowedPort,
            startedAt: forwardStartedAt,
          },
          options.activityLogPath,
        );
      },
    );
  };
  await connection.waitForPeer(PIPE_PAIR_TIMEOUT_MS);
  log("paired");

  if (mode !== "forward") {
    return connection.waitForClose();
  }

  forwardActivityId = randomUUID();
  forwardStartedAt = new Date().toISOString();
  appendPipeActivityRecord(
    {
      id: forwardActivityId,
      kind: "pipe",
      status: "running",
      ...(forwardReason ? { reason: forwardReason } : {}),
      ...(forwardThreadId ? { threadId: forwardThreadId } : {}),
      ...(forwardThreadTitle ? { threadTitle: forwardThreadTitle } : {}),
      host: "localhost",
      port: allowedPort,
      startedAt: forwardStartedAt,
    },
    options.activityLogPath,
  );
  try {
    return await connection.waitForClose();
  } finally {
    appendPipeActivityRecord(
      {
        id: forwardActivityId,
        kind: "pipe",
        status: "succeeded",
        ...(forwardReason ? { reason: forwardReason } : {}),
        ...(forwardThreadId ? { threadId: forwardThreadId } : {}),
        ...(forwardThreadTitle ? { threadTitle: forwardThreadTitle } : {}),
        host: "localhost",
        port: allowedPort,
        startedAt: forwardStartedAt,
        finishedAt: new Date().toISOString(),
      },
      options.activityLogPath,
    );
  }
}
