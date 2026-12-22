import { spawn } from "node:child_process";
import { generateKeyPairSync, randomUUID } from "node:crypto";
import { once } from "node:events";
import { createServer } from "node:http";
import { fileURLToPath } from "node:url";
import { onTestFinished } from "vitest";
import {
  threadNodeContract,
  type IrohHostTransport,
} from "@okouai/api-contracts/contracts/node-tunnel";

const binary = fileURLToPath(
  new URL("../../../../../../crates/target/debug/okou-node", import.meta.url),
);

// Give the native Guest a dispatch and hold the realtime token at the API
// boundary. Outbound dials and local publishers work before presence attaches.
export async function startGuest(runId: string) {
  const threadId = randomUUID();
  const assignment = {
    orgId: "org",
    userId: "user",
    chatThreadId: threadId,
    runId,
    nodeAssignment: { runnerId: randomUUID(), heartbeatGeneration: 1 },
  };
  const payload = Buffer.from(JSON.stringify(assignment)).toString("base64url");
  let state: IrohHostTransport | undefined;
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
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
              v3Channel: "thread-node:" + runId,
              irohRelays: ["https://127.0.0.1:1"],
              irohRelayToken: "local-test",
            }),
          );
          return;
        }
        case threadNodeContract.realtimeToken.path:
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
    get state() {
      return state;
    },
  };
}
