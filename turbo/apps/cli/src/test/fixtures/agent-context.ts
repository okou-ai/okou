import { randomUUID } from "node:crypto";
import { rm, writeFile } from "node:fs/promises";
import { once } from "node:events";
import { createConnection, createServer, type Socket } from "node:net";
import { createInterface } from "node:readline";
import { localChannel } from "@okouai/core/node-tunnel/local-channel";
import { onTestFinished } from "vitest";
import { object } from "zod";

// Stand in for the Guest node on its local Unix registration socket.
export async function agentContextFixture() {
  const runId = randomUUID();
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
  const activity = path + ".json";
  onTestFinished(async () => {
    await rm(activity, { force: true });
    await rm(path, { force: true });
  });
  return {
    node,
    env: {
      OKOU_RUN_ID: runId,
      OKOU_TOKEN: "vm0_sandbox_header." + payload + ".signature",
      OKOU_SANDBOX_NODE: "1",
    },
    activity,
    async record(revision: string) {
      const entries = [
        {
          sequence: 1,
          index: 0,
          kind: "message",
          name: "",
          callId: "",
          excerpt: revision,
        },
      ];
      await writeFile(activity, JSON.stringify({ revision, entries }));
      return entries;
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
        threadId: randomUUID(),
        targets: ["svc:agent:context"],
      });
    },
    connect(prefix: "S" | "T" | "V" | "TV") {
      const socket = createConnection(path);
      onTestFinished(() => {
        socket.destroy();
      });
      const lines = createInterface({ input: socket })[Symbol.asyncIterator]();
      socket.write(prefix);
      return {
        socket,
        async next() {
          const line = await lines.next();
          if (line.done) throw new Error("Context stream closed");
          return object({}).passthrough().parse(JSON.parse(line.value));
        },
      };
    },
  };
}
