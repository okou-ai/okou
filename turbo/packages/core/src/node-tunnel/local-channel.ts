import type { Socket } from "node:net";
import type { StreamChannel } from "./session";
import { ByteStreamChannel } from "./v3/mux";

/** Guest and QUIC channels use the same length-prefixed JSON headers. */
export function localChannel(socket: Socket): StreamChannel {
  socket.on("error", () => {
    socket.destroy();
  });
  return new ByteStreamChannel({
    readable: socket.iterator({ destroyOnReturn: false }),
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
    }),
    onClose(callback) {
      socket.once("close", callback);
    },
    abort() {
      socket.destroy();
    },
  });
}
