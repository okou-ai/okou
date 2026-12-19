import { server } from "../../../../mocks/server";
import { http, HttpResponse } from "msw";
import { generateKeyPairSync, sign } from "node:crypto";
import type { IrohHostTransport } from "@okouai/api-contracts/contracts/node-tunnel";
import { mockEnv } from "../../../../lib/env";
import { now } from "../../../../lib/time";
export const makeIrohTransport = (
  installationId: string,
  opts: { tamperProof?: boolean; relayUrls?: readonly string[] } = {},
): {
  endpointId: string;
  transport: IrohHostTransport;
  sign: (message: string) => string;
} => {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const spki = publicKey.export({ format: "der", type: "spki" });
  const endpointId = spki.subarray(-32).toString("hex");
  const nowSec = Math.floor(now() / 1000);
  const proofMsg = opts.tamperProof
    ? `okou-iroh-endpoint-proof-v3\nwrong-install\n${endpointId}\n${nowSec}`
    : `okou-iroh-endpoint-proof-v3\n${installationId}\n${endpointId}\n${nowSec}`;
  const endpointProof = sign(
    null,
    Buffer.from(proofMsg, "utf8"),
    privateKey,
  ).toString("base64url");

  return {
    endpointId,
    sign: (message) => {
      return sign(null, Buffer.from(message), privateKey).toString("base64url");
    },
    transport: {
      endpointId,
      proofTimestamp: nowSec,
      endpointProof,
      relayUrls: [...(opts.relayUrls ?? ["https://relay.okou.ai"])],
      directAddrs: ["192.168.1.50:51820"],
    },
  };
};

export const OKOU_RELAY_LIST_URL = "https://relay.okou.site/v1/relays";
export const setupOkouRelayEnv = (
  relays: readonly string[] = [
    "https://wnam.relay.okou.site/",
    "https://apac.relay.okou.site/",
  ],
  relayEnv: "preview" | "staging" | "production" = "preview",
) => {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const pkcs8 = privateKey.export({ format: "der", type: "pkcs8" });
  const seedBase64Url = pkcs8.subarray(-32).toString("base64url");
  const spki = publicKey.export({ format: "der", type: "spki" });
  const publicKeyBase64Url = spki.subarray(-32).toString("base64url");
  mockEnv("OKOU_RELAY_ENV", relayEnv);
  mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", seedBase64Url);
  server.use(
    http.get(OKOU_RELAY_LIST_URL, () => {
      return HttpResponse.json({ relays });
    }),
  );
  return { publicKeyBase64Url, seedBase64Url };
};
