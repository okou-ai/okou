import { spawn } from "node:child_process";
import { createConnection, type Socket } from "node:net";
import { object, string, uuid, record, unknown } from "zod";
import { buildRelayClientUrl, type RelayDial } from "./index";
import {
  NodeTunnelError,
  startTunnelSession,
  type NodeTunnelClientInfo,
  type NodeTunnelSession,
  type StreamChannel,
} from "./session";

// Keep the protocol and ticket renewal shared with the browser client. Only
// the Run node owns WebSockets and multiplexing in a Guest.
export function localChannel(socket: Socket): StreamChannel {
  socket.on("error", () => {
    socket.destroy();
  });
  async function read(size: number): Promise<Buffer> {
    for (;;) {
      const data: unknown = socket.read(size);
      if (Buffer.isBuffer(data)) return data;
      if (socket.destroyed || socket.readableEnded)
        throw new Error("Guest node disconnected");
      await new Promise<void>((resolve) => {
        const resume = () => {
          socket.off("readable", resume);
          socket.off("end", resume);
          socket.off("close", resume);
          resolve();
        };
        socket.once("readable", resume);
        socket.once("end", resume);
        socket.once("close", resume);
      });
    }
  }
  async function readHeader() {
    const size = (await read(4)).readUInt32BE();
    if (!size || size > 65536) throw new Error("Invalid Guest node frame");
    return record(string(), unknown()).parse(
      JSON.parse((await read(size)).toString()),
    );
  }
  return {
    readHeader,
    readControl: readHeader,
    async sendHeader(value) {
      const payload = Buffer.from(JSON.stringify(value));
      if (payload.length > 65536) throw new Error("Guest frame too large");
      const size = Buffer.alloc(4);
      size.writeUInt32BE(payload.length);
      await new Promise<void>((resolve, reject) => {
        socket.write(Buffer.concat([size, payload]), (error) => {
          if (error) reject(error);
          else resolve();
        });
      });
    },
    onClose(callback) {
      socket.once("close", callback);
    },
    abort(error) {
      socket.destroy(error);
    },
    pipelinedWritable() {
      return new WritableStream<Uint8Array>({
        write(chunk) {
          return new Promise<void>((resolve, reject) => {
            socket.write(chunk, (error) => {
              if (error) reject(error);
              else resolve();
            });
          });
        },
        close() {
          socket.end();
        },
        abort() {
          socket.destroy();
        },
      });
    },
    body() {
      const reader = socket.iterator({ destroyOnReturn: false });
      return {
        readable: new ReadableStream<Uint8Array>({
          async pull(controller) {
            const chunk = await reader.next();
            if (chunk.done) controller.close();
            else if (Buffer.isBuffer(chunk.value))
              controller.enqueue(chunk.value);
            else controller.error(new Error("Expected binary stream"));
          },
          cancel() {
            socket.destroy();
          },
        }),
        writable: new WritableStream<Uint8Array>({
          write(chunk) {
            return new Promise<void>((resolve, reject) => {
              socket.write(chunk, (error) => {
                if (error) reject(error);
                else resolve();
              });
            });
          },
          close() {
            socket.end();
          },
          abort() {
            socket.destroy();
          },
        }),
        reset() {
          socket.destroy();
        },
      };
    },
  };
}

export function dialGuestRelay(runId: string): RelayDial {
  return async (options) => {
    const control = createConnection({
      path: "/tmp/okou-node-" + uuid().parse(runId) + ".sock",
    });
    const channels = new Set<Socket>();
    const closed = new Promise<string>((resolve) => {
      control.once("close", () => {
        for (const socket of channels) socket.destroy();
        resolve("Guest relay closed");
      });
    });
    const close = () => {
      control.destroy();
    };
    options.signal.addEventListener("abort", close, { once: true });
    try {
      options.signal.throwIfAborted();
      const channel = localChannel(control);
      await channel.sendHeader({ relay: buildRelayClientUrl(options.grant) });
      const { path } = object({ path: string() }).parse(
        await channel.readHeader(),
      );
      control.resume();
      return await startTunnelSession(
        {
          closed,
          close,
          get streamCount() {
            return channels.size;
          },
          open() {
            const socket = createConnection({ path, allowHalfOpen: true });
            channels.add(socket);
            socket.once("close", () => {
              channels.delete(socket);
            });
            return Promise.resolve(localChannel(socket));
          },
        },
        options,
      );
    } catch (error) {
      close();
      throw error;
    } finally {
      options.signal.removeEventListener("abort", close);
    }
  };
}

export interface IrohV3Target {
  readonly endpointId: string;
  readonly relayUrls: readonly string[];
  readonly relayToken?: string;
  readonly directAddrs: readonly string[];
}

export interface IrohV3DialOptions {
  readonly target: IrohV3Target;
  readonly ticket: string;
  readonly expectedNodeId: string;
  readonly client: NodeTunnelClientInfo;
  readonly signal: AbortSignal;
}

export type IrohV3Dial = (
  options: IrohV3DialOptions,
) => Promise<NodeTunnelSession>;

function assertMatchingEndpointId(
  session: NodeTunnelSession,
  expectedEndpointId: string,
): NodeTunnelSession {
  if (
    session.welcome.endpointId &&
    session.welcome.endpointId !== expectedEndpointId
  ) {
    session.close("Endpoint ID mismatch");
    throw new NodeTunnelError(
      "endpoint_mismatch",
      "Target node answered with an unexpected iroh EndpointId",
    );
  }
  return session;
}

/**
 * Dials a Tunnel v3 target through the Sandbox Guest `okou-node` Unix socket.
 * Each opened channel on the returned `streams.sock` maps 1:1 to a native iroh
 * QUIC bidirectional stream (zero Yamux, zero WebRTC).
 */
export function dialGuestIrohV3(runId: string): IrohV3Dial {
  return async (options) => {
    const control = createConnection({
      path: "/tmp/okou-node-" + uuid().parse(runId) + ".sock",
    });
    const channels = new Set<Socket>();
    const closed = new Promise<string>((resolve) => {
      control.once("close", () => {
        for (const socket of channels) socket.destroy();
        resolve("Guest iroh v3 tunnel closed");
      });
    });
    const close = () => {
      control.destroy();
    };
    options.signal.addEventListener("abort", close, { once: true });
    try {
      options.signal.throwIfAborted();
      const channel = localChannel(control);
      await channel.sendHeader({
        endpointId: options.target.endpointId,
        relayUrls: [...options.target.relayUrls],
        ...(options.target.relayToken
          ? { relayToken: options.target.relayToken }
          : {}),
        directAddrs: [...options.target.directAddrs],
      });
      const { path } = object({ path: string() }).parse(
        await channel.readHeader(),
      );
      control.resume();
      const session = await startTunnelSession(
        {
          closed,
          close,
          get streamCount() {
            return channels.size;
          },
          open() {
            const socket = createConnection({ path, allowHalfOpen: true });
            channels.add(socket);
            socket.once("close", () => {
              channels.delete(socket);
            });
            return Promise.resolve(localChannel(socket));
          },
        },
        options,
      );
      return assertMatchingEndpointId(session, options.target.endpointId);
    } catch (error) {
      close();
      throw error;
    } finally {
      options.signal.removeEventListener("abort", close);
    }
  };
}

/**
 * Dials a Tunnel v3 target outside a Sandbox by spawning `okou-node iroh mux`,
 * which establishes a native iroh QUIC connection and maps each Unix socket
 * connection on `streams.sock` 1:1 to a QUIC bidirectional stream.
 */
export function dialProcessIrohV3(binaryPath?: string): IrohV3Dial {
  return async (options) => {
    options.signal.throwIfAborted();
    const command = binaryPath ?? process.env.OKOU_NODE_BIN ?? "okou-node";
    const args = ["iroh", "mux", "--endpoint-id", options.target.endpointId];
    for (const addr of options.target.directAddrs) {
      args.push("--direct-addr", addr);
    }
    for (const relay of options.target.relayUrls) {
      args.push("--relay", relay);
    }
    const child = spawn(command, args, {
      stdio: ["pipe", "pipe", "pipe"],
      env: options.target.relayToken
        ? {
            ...process.env,
            OKOU_IROH_RELAY_TOKEN: options.target.relayToken,
          }
        : process.env,
    });
    const channels = new Set<Socket>();
    let closing = false;
    const closed = new Promise<string>((resolve) => {
      let resolved = false;
      const done = (reason: string) => {
        if (resolved) return;
        resolved = true;
        for (const socket of channels) socket.destroy();
        resolve(reason);
      };
      child.once("exit", () => {
        done("Native iroh v3 process closed");
      });
      child.once("error", () => {
        done("Native iroh v3 process failed");
      });
    });
    const close = () => {
      if (closing) return;
      closing = true;
      for (const socket of channels) socket.destroy();
      child.stdin.end();
      child.kill();
    };
    options.signal.addEventListener("abort", close, { once: true });
    try {
      const ready = await new Promise<{ path: string }>((resolve, reject) => {
        let stdoutBuf = "";
        let stderrBuf = "";
        let settled = false;
        const finish = (fn: () => void) => {
          if (settled) return;
          settled = true;
          options.signal.removeEventListener("abort", onAbort);
          child.off("error", onError);
          child.off("exit", onExit);
          child.stdout.off("data", onStdout);
          child.stderr.off("data", onStderr);
          fn();
        };
        const onAbort = () => {
          finish(() => {
            reject(new Error("Tunnel v3 dial aborted"));
          });
        };
        const onError = (error: Error) => {
          finish(() => {
            reject(error);
          });
        };
        const onExit = (code: number | null, sig: NodeJS.Signals | null) => {
          finish(() => {
            const detail = stderrBuf.trim();
            reject(
              new Error(
                detail
                  ? `okou-node iroh mux exited (${String(code ?? sig ?? "unknown")}): ${detail}`
                  : `okou-node iroh mux exited before ready (${String(code ?? sig ?? "unknown")})`,
              ),
            );
          });
        };
        const onStderr = (chunk: Buffer) => {
          if (stderrBuf.length < 4096) {
            stderrBuf += chunk.toString("utf8");
          }
        };
        const onStdout = (chunk: Buffer) => {
          stdoutBuf += chunk.toString("utf8");
          const newline = stdoutBuf.indexOf("\n");
          if (newline === -1) return;
          const line = stdoutBuf.slice(0, newline).trim();
          finish(() => {
            try {
              const parsed = object({ path: string() }).parse(JSON.parse(line));
              resolve(parsed);
            } catch (error) {
              reject(
                error instanceof Error
                  ? error
                  : new Error("Invalid okou-node iroh mux ready payload"),
              );
            }
          });
        };
        options.signal.addEventListener("abort", onAbort, { once: true });
        child.once("error", onError);
        child.once("exit", onExit);
        child.stdout.on("data", onStdout);
        child.stderr.on("data", onStderr);
      });
      child.stdout.resume();
      child.stderr.resume();
      const session = await startTunnelSession(
        {
          closed,
          close,
          get streamCount() {
            return channels.size;
          },
          open() {
            const socket = createConnection({
              path: ready.path,
              allowHalfOpen: true,
            });
            channels.add(socket);
            socket.once("close", () => {
              channels.delete(socket);
            });
            return Promise.resolve(localChannel(socket));
          },
        },
        options,
      );
      return assertMatchingEndpointId(session, options.target.endpointId);
    } catch (error) {
      close();
      throw error;
    } finally {
      options.signal.removeEventListener("abort", close);
    }
  };
}
