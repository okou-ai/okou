import { generateKeyPairSync, randomUUID } from "node:crypto";
import { createConnection } from "node:net";
import { it, expect, onTestFinished } from "vitest";
import { dialGuestIrohV3 } from "../v3/local";
import { localChannel } from "../local-channel";
import { startGuest } from "./guest-node";

it("publishes local targets under the assigned Thread and withdraws the Run endpoint on exit", async () => {
  const runId = randomUUID();
  const guest = await startGuest(runId);
  const socket = createConnection("/tmp/okou-node-" + runId + ".sock");
  onTestFinished(() => {
    socket.destroy();
  });
  const channel = localChannel(socket);
  await channel.sendHeader({ ports: [3000, 8080], context: false });
  expect(await channel.readHeader()).toEqual({
    runId,
    threadId: guest.threadId,
    targets: ["tcp://127.0.0.1:3000", "tcp://127.0.0.1:8080"],
  });
  await expect
    .poll(() => {
      return guest.endpoints.size;
    })
    .toBe(1);
  socket.destroy();
  await guest.stop();
  expect(guest.withdrawn).toEqual([...guest.endpoints]);
});

it("returns a safe V3 dial cause to the CLI without echoing private address hints", async () => {
  const runId = randomUUID();
  await startGuest(runId);
  await expect(
    dialGuestIrohV3(runId)({
      client: { kind: "cli", version: "1" },
      expectedNodeId: "node",
      ticket: "private-ticket",
      target: {
        endpointId: Buffer.from(
          generateKeyPairSync("ed25519").publicKey.export({
            type: "spki",
            format: "der",
          }),
        )
          .subarray(-32)
          .toString("hex"),
        relayUrls: ["https://user:secret@relay.example"],
        directAddrs: ["10.0.0.1:4444"],
      },
      signal: new AbortController().signal,
    }),
  ).rejects.toMatchObject({
    code: "invalid_address",
    message: "Invalid relay or direct address",
  });
});
