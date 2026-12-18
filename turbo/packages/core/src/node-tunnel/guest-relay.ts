import { createConnection, type Socket } from "node:net";
import { object, string, uuid } from "zod";
import { buildRelayClientUrl, type RelayDial } from "./index";
import { startTunnelSession } from "./session";
import { localChannel } from "./local-channel";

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
