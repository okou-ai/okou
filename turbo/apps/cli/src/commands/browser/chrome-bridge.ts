import type { IncomingMessage } from "node:http";
import { once } from "node:events";
import { closeSync, writeSync } from "node:fs";
import { WebSocketServer } from "ws";
import { boolean, object, string, uuid } from "zod";
import { chromeChannel } from "@okouai/core/node-tunnel/chrome";
import { openCliTunnel } from "../../lib/remote/tunnel";
import { connectChromeDriver } from "./chrome-driver";

const binding = object({ origin: string(), background: boolean() });
export async function runChromeBridge(
  device: string,
  profile: string,
  tab: string,
  key: string,
  options: { title?: string },
) {
  const connectionId = uuid().parse(device);
  const profileId = uuid().parse(profile);
  const reference = tab === "new" ? undefined : uuid().parse(tab);
  const path = "/devtools/browser/" + uuid().parse(key);
  const tunnel = await openCliTunnel({
    connectionId,
    service: "control",
    services: ["svc:chrome"],
  });
  try {
    const stream = await tunnel.session.openStream("svc:chrome", {
      reason: "Use a selected Chrome tab",
      ...tunnel.thread,
    });
    const channel = chromeChannel(stream);
    const selected = binding.parse(
      await channel.exchange({
        kind: "bind",
        profileId,
        tab: reference,
        newTab: !reference,
        // Older Desktop builds reject unknown bind fields.
        title:
          !reference && tunnel.session.welcome.chromeTabGroupTitle
            ? options.title
            : undefined,
      }),
    );
    const server = new WebSocketServer({
      host: "127.0.0.1",
      port: 0,
      path,
      maxPayload: 65536,
      perMessageDeflate: false,
      verifyClient: ({ req }: { req: IncomingMessage }) => {
        return !req.headers.origin;
      },
    });
    try {
      await once(server, "listening");
      const address = server.address();
      if (!address || typeof address === "string")
        throw new Error("Could not bind Chrome adapter");
      const done = new Promise<void>((resolve) => {
        let used = false;
        const deadline = setTimeout(resolve, 30_000);
        deadline.unref();
        server.on("connection", (ws) => {
          if (used) {
            ws.terminate();
            return;
          }
          used = true;
          clearTimeout(deadline);
          ws.once("error", () => {
            return resolve();
          });
          ws.once("close", () => {
            return resolve();
          });
          connectChromeDriver(ws, selected.origin, channel.exchange);
        });
      });
      writeSync(4, JSON.stringify({ port: address.port }) + "\n");
      closeSync(4);
      await Promise.race([done, channel.closed, tunnel.session.closed]);
    } finally {
      for (const ws of server.clients) ws.terminate();
      server.close();
      channel.close();
    }
  } finally {
    tunnel.close("Chrome driver disconnected");
  }
}
