import type { Socket } from "node:net";
import { record, string, unknown } from "zod";
import type { StreamChannel } from "./session";

export async function readSocket(
  socket: Socket,
  size: number,
): Promise<Buffer> {
  for (;;) {
    const data: unknown = socket.read(size);
    if (Buffer.isBuffer(data)) return data;
    if (socket.destroyed || socket.readableEnded)
      throw socket.errored ?? new Error("Guest node disconnected");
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
export function localChannel(socket: Socket): StreamChannel {
  socket.on("error", () => {
    socket.destroy();
  });
  async function readHeader() {
    const size = (await readSocket(socket, 4)).readUInt32BE();
    if (!size || size > 65536) throw new Error("Invalid Guest node frame");
    return record(string(), unknown()).parse(
      JSON.parse((await readSocket(socket, size)).toString()),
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
