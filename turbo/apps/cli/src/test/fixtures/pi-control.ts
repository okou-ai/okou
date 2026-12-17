import { randomUUID } from "node:crypto";
import { rm } from "node:fs/promises";
import { once } from "node:events";
import { createConnection, createServer, type Socket } from "node:net";
import { createInterface } from "node:readline";
import { localChannel } from "@okouai/core/node-tunnel/guest-relay";
import { onTestFinished } from "vitest";
import { object, string } from "zod";

// Stand in for the Guest node on its local Unix registration socket.
export async function piControlFixture() {
  const runId = randomUUID();
  const key = randomUUID();
  const node = createServer();
  node.listen("/tmp/okou-node-" + runId + ".sock");
  await once(node, "listening");
  const connected = once(node, "connection");
  onTestFinished(() => {
    node.close();
  });
  const payload = Buffer.from(
    JSON.stringify({ scope: "okou", capabilities: [], runId }),
  ).toString("base64url");
  const path = "/tmp/okou-context-" + runId + ".sock";
  onTestFinished(async () => {
    await rm(path, { force: true });
  });
  return {
    node,
    env: {
      OKOU_RUN_ID: runId,
      OKOU_TOKEN: "vm0_sandbox_header." + payload + ".signature",
      OKOU_SANDBOX_NODE: "1",
      OKOU_PI_DELEGATION: "1",
    },
    async register() {
      const socket: Socket = (await connected)[0];
      onTestFinished(() => {
        socket.destroy();
      });
      const channel = localChannel(socket);
      await channel.readHeader();
      await channel.sendHeader({
        runId,
        targets: ["svc:agent:context"],
        contextKey: key,
      });
    },
    connect(prefix = "D" + key) {
      const socket = createConnection(path);
      onTestFinished(() => {
        socket.destroy();
      });
      const lines = createInterface({ input: socket })[Symbol.asyncIterator]();
      socket.write(prefix);
      return {
        socket,
        async next(type: string | undefined) {
          for (;;) {
            const line = await lines.next();
            if (line.done) throw new Error("Context stream closed");
            const frame = object({ type: string().optional() })
              .passthrough()
              .parse(JSON.parse(line.value));
            if (frame.type === type) return frame;
          }
        },
      };
    },
  };
}
