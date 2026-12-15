import { boolean, object, string, uuid } from "zod";

export const sandboxBillingClaimsSchema = object({
  threadId: uuid().nullable(),
  modelBillable: boolean(),
  modelUsageProvider: string().min(1),
});

export function decodeSandboxClaims(token: string): unknown {
  const prefix = "vm0_sandbox_";
  if (!token.startsWith(prefix)) {
    throw new Error("Expected sandbox token prefix");
  }
  const payload = token.slice(prefix.length).split(".")[1];
  if (!payload) {
    throw new Error("Expected JWT payload segment");
  }
  return JSON.parse(Buffer.from(payload, "base64url").toString("utf8"));
}
