import { createServer, type AddressInfo, type Socket } from "node:net";
import { describe, expect, it } from "vitest";
import { RelayLink } from "../links";

describe("relay link", () => {
  it("rejects an open aborted while the relay connection is still being set up", async () => {
    // The relay accepts TCP but never answers the WebSocket upgrade.
    const sockets = new Set<Socket>();
    const relay = createServer((socket) => {
      sockets.add(socket);
    });
    await new Promise<void>((resolve) => {
      relay.listen(0, "127.0.0.1", resolve);
    });
    const { port } = relay.address() as AddressInfo;
    try {
      const controller = new AbortController();
      const opening = RelayLink.open(
        `ws://127.0.0.1:${port}/pipe`,
        controller.signal,
      );
      const reason = new Error("user aborted");
      controller.abort(reason);
      await expect(opening).rejects.toBe(reason);
    } finally {
      for (const socket of sockets) socket.destroy();
      await new Promise<void>((resolve) => {
        relay.close(() => {
          resolve();
        });
      });
    }
  });
});
