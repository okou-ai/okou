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

export const standardRelayUrls = [
  "https://apac.relay.okou.site",
  "https://eeur.relay.okou.site",
  "https://enam.relay.okou.site",
  "https://sam.relay.okou.site",
  "https://weur.relay.okou.site",
  "https://wnam.relay.okou.site",
] as const;

export const standardRelayUrlsWithWnamHome = [
  "https://wnam.relay.okou.site",
  ...standardRelayUrls.slice(0, -1),
] as const;

export const setupOkouRelayEnv = (
  relayEnv: "preview" | "staging" | "production" = "preview",
) => {
  const { publicKey, privateKey } = generateKeyPairSync("ed25519");
  const pkcs8 = privateKey.export({ format: "der", type: "pkcs8" });
  const seedBase64Url = pkcs8.subarray(-32).toString("base64url");
  const spki = publicKey.export({ format: "der", type: "spki" });
  const publicKeyBase64Url = spki.subarray(-32).toString("base64url");
  mockEnv("OKOU_RELAY_ENV", relayEnv);
  mockEnv("OKOU_RELAY_TOKEN_PRIVATE_KEY", seedBase64Url);
  return { publicKeyBase64Url };
};
