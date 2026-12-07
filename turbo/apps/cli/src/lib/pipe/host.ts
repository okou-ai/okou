import { connect, type Socket } from "node:net";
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
import { deliverTo, pumpToStream } from "./streams";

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

export function serveOpenRequest(
  connection: PipeConnection,
  stream: PipeStream,
  request: OpenRequest | null,
  log: Log,
): void {
  if (!request || request.v !== PIPE_PROTOCOL_VERSION) {
    stream.reset("Unsupported okou pipe request");
    return;
  }
  startTcp(connection, stream, request.port, log);
}

/** Serves one pipe as the host until either side closes it. */
export async function runPipeHost(
  url: string,
  log: Log,
  options: PipeConnectionOptions = {},
): Promise<string> {
  const connection = await PipeConnection.open(url, "host", {
    ...options,
    log,
  });
  connection.onOpenRequest = (stream, request) => {
    serveOpenRequest(connection, stream, request, log);
  };
  await connection.waitForPeer(PIPE_PAIR_TIMEOUT_MS);
  log("paired");
  return connection.waitForClose();
}
