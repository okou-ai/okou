import { createServer, type Server, type Socket } from "node:net";
import type { DesktopShellPipeGrant } from "@okouai/api-contracts/contracts/desktop-shell";
import {
  PipeConnection,
  type PipeConnectionOptions,
  type PipeStream,
} from "./connection";
import { PIPE_PAIR_TIMEOUT_MS, PIPE_PROTOCOL_VERSION } from "./frames";
import { deliverTo, pumpToStream } from "./streams";

export const DEFAULT_PIPE_RELAY_URL = "wss://pipe.okou.site";

export function pipeRelayUrl(): string {
  return process.env.OKOU_PIPE_RELAY_URL ?? DEFAULT_PIPE_RELAY_URL;
}

export function isAllowedPipeRelayUrl(raw: string): boolean {
  let parsed: URL;
  try {
    parsed = new URL(raw);
  } catch {
    return false;
  }
  if (parsed.protocol === "wss:") {
    return true;
  }
  if (parsed.protocol === "ws:") {
    return (
      parsed.hostname === "127.0.0.1" ||
      parsed.hostname === "localhost" ||
      parsed.hostname === "::1" ||
      parsed.hostname === "[::1]"
    );
  }
  return false;
}

/** Builds an authenticated role- and port-bound relay WebSocket URL from an API-issued pipe grant. */
export function buildSignedPipeUrl(
  grant: DesktopShellPipeGrant,
  role: "client" | "host",
  relayUrl = pipeRelayUrl(),
): string {
  if (!isAllowedPipeRelayUrl(relayUrl)) {
    throw new Error(
      "Pipe relay URL must use wss:// (or loopback plain WebSocket)",
    );
  }
  const url = new URL(`/v1/pipes/${grant.pipeId}`, relayUrl);
  url.searchParams.set("role", role);
  url.searchParams.set("sub", grant.sub);
  url.searchParams.set("port", String(grant.port));
  url.searchParams.set("exp", String(grant.exp));
  url.searchParams.set(
    "sig",
    role === "client" ? grant.clientSig : grant.hostSig,
  );
  return url.toString();
}

/** Starts the host end of the pipe on the target computer. */
export type WakeHost = () => Promise<void>;

/**
 * Opens a client pipe, wakes the host, and waits until both ends are paired.
 */
export async function connectPipe(
  clientUrl: string,
  wakeHost: WakeHost,
  options: PipeConnectionOptions = {},
): Promise<PipeConnection> {
  if (!isAllowedPipeRelayUrl(clientUrl)) {
    throw new Error(
      "Pipe relay URL must use wss:// (or loopback plain WebSocket)",
    );
  }
  const connection = await PipeConnection.open(clientUrl, "client", options);
  try {
    await wakeHost();
    await connection.waitForPeer(PIPE_PAIR_TIMEOUT_MS);
  } catch (error) {
    connection.close("Pipe setup failed");
    throw error;
  }
  return connection;
}

export interface PipeThreadMetadata {
  readonly threadId?: string;
  readonly threadTitle?: string;
}

function forwardSocket(
  connection: PipeConnection,
  socket: Socket,
  remotePort: number,
  log: (message: string) => void,
  reason?: string,
  thread?: PipeThreadMetadata,
): void {
  socket.pause();
  let stream: PipeStream | null = null;
  // Listen before the stream opens: a local client can reset at any time.
  socket.on("error", (error) => {
    stream?.reset(error.message);
    socket.destroy();
  });
  connection
    .openStream({
      v: PIPE_PROTOCOL_VERSION,
      port: remotePort,
      ...(reason ? { reason } : {}),
      ...(thread?.threadId ? { threadId: thread.threadId } : {}),
      ...(thread?.threadTitle ? { threadTitle: thread.threadTitle } : {}),
    })
    .then(
      (opened) => {
        if (socket.destroyed) {
          opened.reset("The local connection closed");
          return;
        }
        stream = opened;
        opened.handlers = {
          onData: deliverTo(socket, opened),
          onEnd: () => {
            socket.end();
          },
          onReset: (message) => {
            log(`connection reset: ${message}`);
            socket.destroy();
          },
        };
        socket.resume();
        void pumpToStream(socket, opened).catch(() => {
          socket.destroy();
        });
      },
      (error: unknown) => {
        log(
          `could not open remote port ${remotePort}: ${error instanceof Error ? error.message : String(error)}`,
        );
        socket.destroy();
      },
    );
}

/** Listens on a sandbox loopback port and forwards each connection. */
export async function serveForward(
  connection: PipeConnection,
  localPort: number,
  remotePort: number,
  log: (message: string) => void,
  reason?: string,
  thread?: PipeThreadMetadata,
): Promise<Server> {
  // Half-close is forwarded as END, so keep each direction open until its
  // own side ends.
  const server = createServer({ allowHalfOpen: true }, (socket) => {
    forwardSocket(connection, socket, remotePort, log, reason, thread);
  });
  await new Promise<void>((resolve, reject) => {
    server.once("error", reject);
    server.listen(localPort, "127.0.0.1", () => {
      server.off("error", reject);
      resolve();
    });
  });
  return server;
}
