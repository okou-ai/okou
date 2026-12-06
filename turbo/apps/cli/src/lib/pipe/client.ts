import { randomBytes } from "node:crypto";
import { createServer, type Server, type Socket } from "node:net";
import type { Readable, Writable } from "node:stream";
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

/** A fresh 256-bit pipe ID; it is the only secret protecting the pipe. */
export function createPipeUrl(relayUrl = pipeRelayUrl()): string {
  const pipeId = randomBytes(32).toString("base64url");
  return new URL(`/v1/pipes/${pipeId}`, relayUrl).toString();
}

/** Starts the host end of `pipeUrl` on the target computer. */
export type WakeHost = (pipeUrl: string) => Promise<void>;

/**
 * Opens a client pipe, wakes the host, and waits until both ends are paired.
 */
export async function connectPipe(
  wakeHost: WakeHost,
  options: PipeConnectionOptions & { readonly pipeUrl?: string } = {},
): Promise<PipeConnection> {
  const pipeUrl = options.pipeUrl ?? createPipeUrl();
  const connection = await PipeConnection.open(pipeUrl, "client", options);
  try {
    await wakeHost(pipeUrl);
    await connection.waitForPeer(PIPE_PAIR_TIMEOUT_MS);
  } catch (error) {
    connection.close("Pipe setup failed");
    throw error;
  }
  return connection;
}

export interface ExecStdio {
  readonly stdin: Readable;
  readonly stdout: Writable;
  readonly stderr: Writable;
}

/** Runs a remote command over the pipe and resolves with its exit status. */
export async function runRemoteExec(
  connection: PipeConnection,
  argv: string[],
  stdio: ExecStdio,
): Promise<number> {
  const stream = await connection.openStream({
    v: PIPE_PROTOCOL_VERSION,
    service: "exec",
    argv,
  });
  const exit = new Promise<number>((resolve, reject) => {
    stream.handlers = {
      onData: deliverTo(stdio.stdout, stream),
      onEnd: () => {
        // stdout of the remote command ended; EXIT carries completion.
      },
      onStderr: (chunk) => {
        stdio.stderr.write(chunk);
      },
      onExit: resolve,
      onReset: (message) => {
        reject(new Error(message));
      },
    };
  });
  void pumpToStream(stdio.stdin, stream).catch(() => {
    // The stream closed while forwarding input; the exit status reports why.
  });
  return exit;
}

function forwardSocket(
  connection: PipeConnection,
  socket: Socket,
  remotePort: number,
  log: (message: string) => void,
): void {
  socket.pause();
  let stream: PipeStream | null = null;
  // Listen before the stream opens: a local client can reset at any time.
  socket.on("error", (error) => {
    stream?.reset(error.message);
    socket.destroy();
  });
  connection
    .openStream({ v: PIPE_PROTOCOL_VERSION, service: "tcp", port: remotePort })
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
): Promise<Server> {
  // Half-close is forwarded as END, so keep each direction open until its
  // own side ends.
  const server = createServer({ allowHalfOpen: true }, (socket) => {
    forwardSocket(connection, socket, remotePort, log);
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
