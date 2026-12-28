import { generateKeyPairSync, randomUUID } from "node:crypto";
import { createConnection, createServer } from "node:net";
import { once } from "node:events";
import { it, expect, onTestFinished } from "vitest";
import { dialGuestIrohV3 } from "../v3/local";
import { localChannel } from "../local-channel";
import { startGuest } from "./guest-node";

it("publishes local targets and withdraws an idle Run without contacting the relay", async () => {
  let connections = 0;
  const relay = createServer((socket) => {
    connections++;
    socket.destroy();
  });
  relay.listen(0, "127.0.0.1");
  await once(relay, "listening");
  onTestFinished(() => {
    relay.close();
  });
  const address = relay.address();
  if (!address || typeof address === "string")
    throw new Error("Expected local relay");
  const runId = randomUUID();
  const guest = await startGuest(runId, "http://127.0.0.1:" + address.port);
  await expect
    .poll(() => {
      return guest.epoch;
    })
    .toBeDefined();
  const initialEpoch = guest.epoch;
  const socket = createConnection("/tmp/okou-node-" + runId + ".sock");
  onTestFinished(() => {
    socket.destroy();
  });
  const channel = localChannel(socket);
  await channel.sendHeader({
    ports: [3000, 8080],
    agentPort: 9090,
    context: false,
  });
  expect(await channel.readHeader()).toEqual({
    runId,
    threadId: guest.threadId,
    targets: ["tcp://127.0.0.1:3000", "tcp://127.0.0.1:8080", "svc:agent"],
  });
  await expect
    .poll(() => {
      return guest.epoch;
    })
    .not.toBe(initialEpoch);
  expect(guest.endpoints.size).toBe(1);
  socket.destroy();
  await guest.stop();
  expect(guest.withdrawn).toEqual([...guest.endpoints]);
  expect(connections).toBe(0);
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
