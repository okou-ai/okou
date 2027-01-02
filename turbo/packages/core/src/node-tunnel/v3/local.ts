import { spawn } from "node:child_process";
import { createConnection, type Socket } from "node:net";
import type { Writable } from "node:stream";
import { literal, object, string, uuid } from "zod";
import { reader } from "it-reader";
import { localChannel } from "../local-channel";
import {
  NodeTunnelError,
  startTunnelSession,
  type NodeTunnelClientInfo,
  type NodeTunnelSession,
} from "../session";
import { ByteStreamChannel } from "./mux";

const guestDialErrors = new Map([
  ["invalid_endpoint", "Invalid target endpoint ID"],
  ["invalid_address", "Invalid relay or direct address"],
  ["endpoint_setup", "Could not initialize the local QUIC endpoint"],
  ["dial_timeout", "Timed out connecting to the QUIC endpoint"],
  ["handshake_failed", "QUIC handshake authentication failed"],
  ["connect_start", "Could not initiate the QUIC connection"],
  ["connection_failed", "QUIC connection failed during dial"],
  ["stream_socket", "Could not create the local stream socket"],
]);

const readySchema = object({ path: string(), streamProtocol: literal(4) });
const MAX_RECORD = 64 * 1024;
const LOCAL_READ_HWM = 16;

function sendCancelId(control: Writable, id: number): void {
  if (
    !control.writable ||
    !Number.isInteger(id) ||
    id <= 0 ||
    id > 0xffff_ffff
  ) {
    return;
  }
  const frame = Buffer.allocUnsafe(4);
  frame.writeUInt32BE(id);
  control.write(frame);
}

function waitDrain(socket: Socket): Promise<void> {
  return new Promise<void>((resolve, reject) => {
    const cleanup = () => {
      socket.off("drain", onDrain);
      socket.off("close", onClose);
      socket.off("error", onError);
    };
    const onDrain = () => {
      cleanup();
      resolve();
    };
    const onClose = () => {
      cleanup();
      reject(new Error("Local stream socket closed"));
    };
    const onError = (error: Error) => {
      cleanup();
      reject(error);
    };
    socket.once("drain", onDrain);
    socket.once("close", onClose);
    socket.once("error", onError);
    if (socket.destroyed) onClose();
  });
}

// A local zero-length record carries a clean half-close. A broken Unix
// socket cancels both QUIC halves. These records never leave the device.
async function localIrohChannel(socket: Socket, control: Writable) {
  socket.on("error", () => {
    socket.destroy();
  });
  const records = reader<ArrayBufferLike>(
    socket.iterator({ destroyOnReturn: false }),
  );
  async function read(size: number) {
    const chunk = await records.next(size);
    if (chunk.done) throw new Error("Guest node disconnected");
    return chunk.value;
  }
  const id = (await read(4)).subarray();
  const abort = () => {
    if (socket.destroyed) return;
    // The data socket may be blocked on QUIC flow control. The private
    // control pipe carries only cancellation IDs after setup.
    if (control.writable) control.write(id);
    socket.destroy();
  };
  return new ByteStreamChannel({
    onClose(callback) {
      socket.once("close", callback);
    },
    abort,
    readable: new ReadableStream<Uint8Array>(
      {
        async pull(controller) {
          const size = (await read(4)).getUint32(0);
          if (size === 0) {
            controller.close();
            await records.return();
            socket.resume();
            return;
          }
          if (size > MAX_RECORD) {
            abort();
            throw new Error("Invalid local QUIC record size");
          }
          controller.enqueue((await read(size)).subarray());
        },
        cancel: abort,
      },
      { highWaterMark: LOCAL_READ_HWM },
    ),
    writable: new WritableStream<Uint8Array>({
      async write(bytes) {
        if (socket.destroyed || !socket.writable) {
          throw new Error("Local stream socket closed");
        }
        for (let offset = 0; offset < bytes.length; offset += MAX_RECORD) {
          const part = bytes.subarray(offset, offset + MAX_RECORD);
          const record = Buffer.allocUnsafe(4 + part.length);
          record.writeUInt32BE(part.length);
          record.set(part, 4);
          if (!socket.write(record)) {
            await waitDrain(socket);
          }
        }
      },
      close() {
        if (socket.destroyed || socket.writableFinished) return;
        if (!socket.writable && !socket.writableEnded) {
          throw new Error("Local stream socket closed");
        }
        return new Promise<void>((resolve, reject) => {
          const cleanup = () => {
            socket.off("finish", onFinish);
            socket.off("error", onError);
            socket.off("close", onClose);
          };
          const onFinish = () => {
            cleanup();
            resolve();
          };
          const onError = (error: Error) => {
            cleanup();
            reject(error);
          };
          const onClose = () => {
            cleanup();
            if (socket.writableFinished) resolve();
            else reject(new Error("Local stream socket closed"));
          };
          socket.once("finish", onFinish);
          socket.once("error", onError);
          socket.once("close", onClose);
          if (!socket.writableEnded) {
            socket.end(Buffer.alloc(4));
          }
        });
      },
      abort,
    }),
  });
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

/**
 * Dials a Tunnel v3 target through the Sandbox Guest `okou-node` Unix socket.
 * Each opened channel on the returned `streams.sock` maps 1:1 to a native iroh
 * QUIC bidirectional stream.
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
      const reply = await channel.readHeader();
      if (typeof reply.error === "string") {
        const detail = guestDialErrors.get(reply.error);
        throw new NodeTunnelError(
          detail ? reply.error : "dial_failed",
          detail ?? "Guest QUIC dial failed",
        );
      }
      const { path } = readySchema.parse(reply);
      control.resume();
      const session = await startTunnelSession(
        {
          closed,
          close,
          get streamCount() {
            return channels.size;
          },
          localStream: {
            path,
            cancel(id) {
              sendCancelId(control, id);
            },
          },
          open() {
            const socket = createConnection({ path, allowHalfOpen: true });
            channels.add(socket);
            socket.once("close", () => {
              channels.delete(socket);
            });
            return localIrohChannel(socket, control);
          },
        },
        { ...options, expectedEndpointId: options.target.endpointId },
      );
      return session;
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
    child.stdin.on("error", () => {
      child.kill();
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
              const parsed = readySchema.parse(JSON.parse(line));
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
          localStream: {
            path: ready.path,
            cancel(id) {
              sendCancelId(child.stdin, id);
            },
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
            return localIrohChannel(socket, child.stdin);
          },
        },
        { ...options, expectedEndpointId: options.target.endpointId },
      );
      return session;
    } catch (error) {
      close();
      throw error;
    } finally {
      options.signal.removeEventListener("abort", close);
    }
  };
}
