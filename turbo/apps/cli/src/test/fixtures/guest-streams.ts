import { randomUUID } from "node:crypto";
import { once } from "node:events";
import { createServer, type Server, type Socket } from "node:net";
import { localChannel } from "@okouai/core/node-tunnel/local-channel";
import {
  TestNode,
  TestStream,
  type NodeHandlers,
} from "@okouai/core/node-tunnel/__tests__/test-node";
import { onTestFinished } from "vitest";

// Guest stream protocol 4 carries length-prefixed data and an explicit FIN.
async function* records(socket: Socket) {
  let pending = Buffer.alloc(0);
  for await (const chunk of socket.iterator({ destroyOnReturn: false })) {
    pending = Buffer.concat([pending, chunk]);
    while (pending.length >= 4) {
      const size = pending.readUInt32BE();
      if (size === 0) return;
      if (pending.length < size + 4) break;
      yield pending.subarray(4, 4 + size);
      pending = pending.subarray(4 + size);
    }
  }
}

export function guestStreams(
  runId: string,
  handlers: NodeHandlers,
  existing?: Server,
) {
  const node = new TestNode(handlers);
  const sockets = new Set<Socket>();
  const path = "/tmp/guest-test-" + randomUUID() + ".sock";
  let streamId = 0;
  const listener = createServer({ allowHalfOpen: true }, (socket) => {
    sockets.add(socket);
    socket.on("error", () => {
      socket.destroy();
    });
    const id = Buffer.alloc(4);
    id.writeUInt32BE(++streamId);
    socket.write(id);
    const channel = new TestStream({
      readable: records(socket),
      writable: new WritableStream<Uint8Array>({
        write(chunk) {
          const header = Buffer.alloc(4);
          header.writeUInt32BE(chunk.byteLength);
          socket.write(Buffer.concat([header, chunk]));
        },
        close() {
          socket.end(Buffer.alloc(4));
        },
      }),
      abort() {
        socket.destroy();
      },
      onClose(callback) {
        socket.once("close", callback);
      },
    });
    void node.serve(channel).catch(() => {
      socket.destroy();
    });
  });
  const ready = once(listener, "listening");
  listener.listen(path);
  const control =
    existing ?? createServer().listen("/tmp/okou-node-" + runId + ".sock");
  async function handshake(socket: Socket) {
    sockets.add(socket);
    const channel = localChannel(socket);
    await channel.readHeader();
    await ready;
    await channel.sendHeader({ path, streamProtocol: 4 });
    socket.resume();
  }
  control.once("connection", (socket: Socket) => {
    void handshake(socket).catch(() => {
      socket.destroy();
    });
  });
  const close = () => {
    for (const socket of sockets) socket.destroy();
    if (!existing) control.close();
    listener.close();
  };
  onTestFinished(close);
  return { close };
}
