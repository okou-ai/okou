import { createConnection, type Socket } from "node:net";
import { object, string, uuid, record, unknown } from "zod";
import { buildRelayClientUrl, type openRelayTunnel } from "./index";
import { startTunnelSession, type StreamChannel } from "./session";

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

export function dialGuestRelay(runId: string): typeof openRelayTunnel {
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
