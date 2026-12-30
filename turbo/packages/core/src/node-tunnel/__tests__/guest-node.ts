import { decode, encode } from "@ably/msgpack-js";
import { WebSocketServer } from "ws";
import { array, number, object, string } from "zod";
import { spawn } from "node:child_process";
import { generateKeyPairSync, randomUUID } from "node:crypto";
import { once } from "node:events";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";
import { onTestFinished } from "vitest";
import {
  threadNodeContract,
  type ThreadNodeTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";

const binary = fileURLToPath(
  new URL("../../../../../../crates/target/debug/okou-node", import.meta.url),
);

// A local API and Ably peer drive the native host through real admission.
export async function startGuest(runId: string, onDemandRelayUrl?: string) {
  const threadId = randomUUID();
  const assignment = {
    orgId: "org",
    userId: "user",
    chatThreadId: threadId,
    runId,
    nodeAssignment: { runnerId: randomUUID(), heartbeatGeneration: 1 },
  };
  const payload = Buffer.from(JSON.stringify(assignment)).toString("base64url");
  let state: ThreadNodeTransport | undefined;
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const channel = "thread-node:" + runId;
  const endpoints = new Set<string>();
  const withdrawn: string[] = [];
  const api = createServer((request, response) => {
    const chunks: Buffer[] = [];
    request.on("data", (chunk: Buffer) => {
      chunks.push(chunk);
    });
    request.once("end", () => {
      const body: unknown = JSON.parse(Buffer.concat(chunks).toString());
      switch (request.url) {
        case threadNodeContract.register.path:
        case threadNodeContract.state.path: {
          const updating = request.url === threadNodeContract.state.path;
          const route = updating
            ? threadNodeContract.state
            : threadNodeContract.register;
          const { irohTransport } = route.body.parse(body);
          if (updating) {
            if (!endpoints.has(irohTransport.endpointId)) {
              response.writeHead(409).end();
              return;
            }
            state = irohTransport;
          } else {
            endpoints.add(irohTransport.endpointId);
          }
          response.end(
            JSON.stringify({
              keys: [
                {
                  kid: "test",
                  publicKey: publicKey.export({ format: "jwk" }).x,
                },
              ],
              runId,
              nodeId: threadId,
              subject: "org:user",
              v3Channel: channel,
              ...(onDemandRelayUrl ? { relayOnDemand: true } : {}),
              irohRelays: [onDemandRelayUrl ?? "https://127.0.0.1:1"],
              irohRelayToken: "local-test",
            }),
          );
          return;
        }
        case threadNodeContract.realtimeToken.path:
          response.end(
            JSON.stringify({
              keyName: "test",
              timestamp: Date.now(),
              nonce: runId,
              mac: "test",
              capability: "{}",
            }),
          );
          return;
        case "/keys/test/requestToken":
          response.end(
            JSON.stringify({
              token: "fixture",
              clientId: assignment.userId,
              issued: Date.now(),
              expires: Date.now() + 3600000,
            }),
          );
          return;
        case threadNodeContract.unregister.path:
          withdrawn.push(
            threadNodeContract.unregister.body.parse(body).endpointId,
          );
          response.end('{"ok":true}');
          return;
        default:
          response.writeHead(404).end();
      }
    });
  });
  const realtime = new WebSocketServer({ server: api });
  let epoch: string | undefined;
  realtime.on("connection", (peer) => {
    peer.send(encode({ action: 4, connectionId: runId }));
    peer.on("message", (frame) => {
      if (!Buffer.isBuffer(frame)) throw new Error("Expected MessagePack");
      const { action, msgSerial, presence } = object({
        action: number(),
        msgSerial: number().nullish(),
        presence: array(
          object({ data: object({ epoch: string() }).nullish() }),
        ).nullish(),
      }).parse(decode(frame));
      switch (action) {
        case 10: // ATTACH
          peer.send(encode({ action: 11, channel }));
          break;
        case 14: // PRESENCE
          epoch = presence?.[0]?.data?.epoch;
          peer.send(encode({ action: 1, msgSerial, count: 1 }));
          break;
        case 7: // CLOSE
          peer.send(encode({ action: 8 }));
          break;
      }
    });
  });
  api.listen(0, "127.0.0.1");
  await once(api, "listening");
  const address = api.address();
  if (!address || typeof address === "string") {
    throw new Error("Expected local API");
  }
  const child = spawn(binary, ["sandbox", runId], {
    env: {
      ...process.env,
      OKOU_TOKEN: "vm0_sandbox_test." + payload + ".proxy",
      OKOU_API_BACKEND_URL: "http://127.0.0.1:" + address.port,
    },
  });
  const exit = once(child, "exit");
  const stop = async () => {
    if (!child.stdin.writableEnded) {
      child.stdin.end();
    }
    await exit;
  };
  onTestFinished(async () => {
    await stop();
    for (const peer of realtime.clients) peer.terminate();
    realtime.close();
    api.close();
    api.closeAllConnections();
  });
  await Promise.race([
    once(child.stdout, "data"),
    exit.then(() => {
      throw new Error("Guest exited before readiness");
    }),
  ]);
  return {
    threadId,
    endpoints,
    withdrawn,
    stop,
    privateKey,
    get epoch() {
      return epoch;
    },
    requestRelay() {
      for (const peer of realtime.clients) {
        peer.send(
          encode({
            action: 15,
            channel,
            messages: [{ name: "relayRequested" }],
          }),
        );
      }
    },
    get state() {
      return epoch ? state : undefined;
    },
  };
}
