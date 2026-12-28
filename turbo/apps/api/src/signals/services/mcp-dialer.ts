import { createHash, hkdfSync, randomUUID, timingSafeEqual } from "node:crypto";
import { EncryptJWT, jwtDecrypt } from "jose";
import { number, object, string, uuid, type infer as Infer } from "zod";
import { computerServiceSchema } from "@okouai/api-contracts/validators/remote-device-approval";
import { irohEndpointIdSchema } from "@okouai/api-contracts/contracts/node-tunnel";
import { env } from "../../lib/env";
import { nowDate } from "../../lib/time";
import { settle } from "../utils";

// This proof-bound delegation is only meaningful to the dialer exchange. It
// cannot authenticate an API request or open a node stream on its own.
const issuer = "okou-mcp";
const audience = "okou-node-dialer";
const type = "okou-dialer+jwt";
function key() {
  return new Uint8Array(
    hkdfSync(
      "sha256",
      Buffer.from(env("SECRETS_ENCRYPTION_KEY"), "hex"),
      "",
      "okou-mcp-dialer-v1",
      32,
    ),
  );
}
const claims = object({
  userId: string().min(1),
  orgId: string().min(1),
  clientId: string().min(1),
  deviceId: uuid(),
  endpointId: irohEndpointIdSchema,
  service: computerServiceSchema,
  challenge: string().regex(/^[a-f0-9]{64}$/u),
  exp: number().int().positive(),
  browserSessionId: uuid(),
  generation: number().int(),
  memberId: string().optional(),
  revision: number().int(),
});
export type DialerPermit = Infer<typeof claims>;

export async function issuePermit(
  input: Omit<DialerPermit, "browserSessionId">,
) {
  return await new EncryptJWT({ ...input, browserSessionId: randomUUID() })
    .setProtectedHeader({ alg: "dir", enc: "A256GCM", typ: type })
    .setIssuer(issuer)
    .setAudience(audience)
    .encrypt(key());
}

export async function readPermit(
  permit: string,
  verifier: string,
  signal: AbortSignal,
) {
  const decoded = await settle(
    jwtDecrypt(permit, key(), {
      issuer,
      audience,
      typ: type,
      clockTolerance: 0,
      currentDate: nowDate(),
      keyManagementAlgorithms: ["dir"],
      contentEncryptionAlgorithms: ["A256GCM"],
    }),
    signal,
  );
  if (!decoded.ok) {
    return;
  }
  const parsed = claims.safeParse(decoded.value.payload);
  if (
    !parsed.success ||
    !timingSafeEqual(
      Buffer.from(parsed.data.challenge, "hex"),
      createHash("sha256").update(verifier).digest(),
    )
  ) {
    return;
  }
  return parsed.data;
}
