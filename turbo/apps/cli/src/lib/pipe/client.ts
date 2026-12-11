import { createServer, type Server, type Socket } from "node:net";
import type { DesktopShellPipeGrant } from "@okouai/api-contracts/contracts/desktop-shell";
import { ApiRequestError } from "../api/core/client-factory";
import {
  PipeConnection,
  type PipeConnectionOptions,
  type PipeStream,
} from "./connection";
import { PIPE_PAIR_TIMEOUT_MS, PIPE_PROTOCOL_VERSION } from "./frames";
import { deliverTo, pumpToStream } from "./streams";

export const DEFAULT_PIPE_RELAY_URL = "wss://pipe.okou.site";
const DEFAULT_DIRECT_WAKE_RETRY_DELAYS_MS = [3_000, 8_000, 18_000, 35_000];

export function pipeRelayUrl(): string {
  return process.env.OKOU_PIPE_RELAY_URL ?? DEFAULT_PIPE_RELAY_URL;
}

export function resolveGrantRelayUrl(grant: DesktopShellPipeGrant): string {
  return (
    process.env.OKOU_PIPE_RELAY_URL ?? grant.relayUrl ?? DEFAULT_PIPE_RELAY_URL
  );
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

type SignedPipeGrant = Pick<
  DesktopShellPipeGrant,
  "pipeId" | "sub" | "port" | "exp" | "clientSig"
> & {
  readonly hostSig?: string;
};

/** Builds an authenticated role- and port-bound relay WebSocket URL from an API-issued pipe grant. */
export function buildSignedPipeUrl(
  grant: SignedPipeGrant,
  role: "client" | "host",
  relayUrl = pipeRelayUrl(),
): string {
  if (!isAllowedPipeRelayUrl(relayUrl)) {
    throw new Error(
      "Pipe relay URL must use wss:// (or loopback plain WebSocket)",
    );
  }
  const sig = role === "client" ? grant.clientSig : grant.hostSig;
  if (!sig) {
    throw new Error(`Pipe grant does not include a ${role} signature`);
  }
  const url = new URL(`/v1/pipes/${grant.pipeId}`, relayUrl);
  url.searchParams.set("role", role);
  url.searchParams.set("sub", grant.sub);
  url.searchParams.set("port", String(grant.port));
  url.searchParams.set("exp", String(grant.exp));
  url.searchParams.set("sig", sig);
  return url.toString();
}

/** Starts the host end of the pipe on the target computer. */
export type WakeHost = () => Promise<void>;

export interface DirectPipeOptions extends PipeConnectionOptions {
  readonly pairTimeoutMs?: number;
  readonly wakeRetryDelaysMs?: readonly number[];
}

/**
 * Opens a client pipe whose host was already woken via stateless Ably `pipeWake`,
 * re-pushing the idempotent wake notification on bounded intervals if the host
 * has not paired yet.
 */
export async function connectDirectPipe(
  clientUrl: string,
  retryWake: WakeHost,
  options: DirectPipeOptions = {},
): Promise<PipeConnection> {
  if (!isAllowedPipeRelayUrl(clientUrl)) {
    throw new Error(
      "Pipe relay URL must use wss:// (or loopback plain WebSocket)",
    );
  }
  const connection = await PipeConnection.open(clientUrl, "client", options);
  const pairTimeoutMs = options.pairTimeoutMs ?? PIPE_PAIR_TIMEOUT_MS;
  const retryDelaysMs =
    options.wakeRetryDelaysMs ?? DEFAULT_DIRECT_WAKE_RETRY_DELAYS_MS;

  const timers: Array<ReturnType<typeof setTimeout>> = [];
  let finished = false;
  let rejectTerminal: ((error: Error) => void) | null = null;
  const terminalError = new Promise<never>((_, reject) => {
    rejectTerminal = reject;
  });

  const cleanupTimers = () => {
    finished = true;
    for (const timer of timers) {
      clearTimeout(timer);
    }
    timers.length = 0;
  };

  for (const delayMs of retryDelaysMs) {
    if (delayMs >= pairTimeoutMs) continue;
    const timer = setTimeout(() => {
      if (finished || connection.closed) return;
      void retryWake().catch((error: unknown) => {
        if (finished) return;
        if (
          error instanceof ApiRequestError &&
          (error.status === 401 ||
            error.status === 403 ||
            error.status === 404 ||
            error.status === 409)
        ) {
          rejectTerminal?.(error);
          return;
        }
        options.log?.(
          `direct pipe wake retry failed: ${error instanceof Error ? error.message : String(error)}`,
        );
      });
    }, delayMs);
    timer.unref?.();
    timers.push(timer);
  }

  try {
    await Promise.race([connection.waitForPeer(pairTimeoutMs), terminalError]);
  } catch (error) {
    cleanupTimers();
    connection.close("Pipe setup failed");
    throw error;
  }
  cleanupTimers();
  return connection;
}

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
