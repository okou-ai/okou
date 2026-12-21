import { createServer, type Server, type Socket } from "node:net";
import type { NodeTunnelStream } from "@okouai/core/node-tunnel/session";
import type { CliTunnel } from "./tunnel";

function messageOf(error: unknown): string {
  return error instanceof Error ? error.message : String(error);
}

export function bridge(
  socket: Socket,
  stream: NodeTunnelStream,
  log: (message: string) => void,
): void {
  const writer = stream.writable.getWriter();
  const toNode = async () => {
    socket.resume();
    // Keep the socket open after its read side ends (half-close).
    for await (const chunk of socket.iterator({ destroyOnReturn: false })) {
      await writer.write(
        typeof chunk === "string" ? Buffer.from(chunk) : Buffer.from(chunk),
      );
    }
    await writer.close();
  };
  const fromNode = async () => {
    const reader = stream.readable.getReader();
    for (;;) {
      const { value, done } = await reader.read();
      if (done) break;
      if (!socket.write(value)) {
        await new Promise<void>((resolve, reject) => {
          const closed = () => {
            socket.off("drain", drained);
            reject(new Error("Local connection closed during write"));
          };
          const drained = () => {
            socket.off("close", closed);
            resolve();
          };
          socket.once("close", closed);
          socket.once("drain", drained);
          if (socket.destroyed) closed();
        });
      }
    }
    socket.end();
  };
  void toNode().catch(() => {
    stream.reset("cancelled", "The local connection closed");
    socket.destroy();
  });
  void fromNode().catch((error: unknown) => {
    log(`connection reset: ${messageOf(error)}`);
    socket.destroy();
  });
}

/**
 * Listens on 127.0.0.1:<localPort>; each accepted connection opens a
 * stream to the selected TCP address or the peer Sandbox agent.
 */
export async function serveTunnelForward(
  tunnel: CliTunnel,
  localPort: number,
  address: string,
  log: (message: string) => void,
  reason: string,
  lifetime?: AbortSignal,
): Promise<Server> {
  const target =
    address === "svc:agent" || address === "svc:agent:context"
      ? address
      : `tcp://${address}`;
  // Half-close is forwarded as FIN, so keep each direction open until its
  // own side ends.
  const server = createServer({ allowHalfOpen: true }, (socket) => {
    if (lifetime?.aborted) {
      socket.destroy();
      return;
    }
    const stop = () => {
      socket.destroy();
    };
    lifetime?.addEventListener("abort", stop, { once: true });
    socket.once("close", () => {
      lifetime?.removeEventListener("abort", stop);
    });
    socket.pause();
    let stream: NodeTunnelStream | null = null;
    socket.on("error", () => {
      stream?.reset("cancelled", "The local connection failed");
      socket.destroy();
    });
    async function open() {
      await tunnel.beforeOpen?.();
      if (socket.destroyed) throw new Error("Local connection closed");
      return tunnel.session.openStream(target, {
        signal: lifetime,
        ...(tunnel.managed ? {} : { reason, ...tunnel.thread }),
      });
    }
    open().then(
      (opened) => {
        if (socket.destroyed) {
          opened.reset("cancelled", "The local connection closed");
          return;
        }
        stream = opened;
        bridge(socket, opened, log);
      },
      (error: unknown) => {
        log(`could not open ${target}: ${messageOf(error)}`);
        socket.destroy();
      },
    );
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
