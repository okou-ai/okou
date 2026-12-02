import { createHmac } from "node:crypto";
import { object, string } from "zod";
import { env } from "../../../../lib/env";
import { now } from "../../../../lib/time";

/** Wire format emitted before sharing cards carried an access revision. */
export function legacyChannelSharingToken(
  platform: "slack" | "feishu",
  currentToken: string,
) {
  const [encoded] = currentToken.split(".");
  const { accessRevision: _revision, ...state } = object({
    accessRevision: string().min(1),
  })
    .passthrough()
    .parse(JSON.parse(Buffer.from(encoded!, "base64url").toString()));
  const data = { ...state, version: 1, issuedAt: now() - 24 * 60 * 60_000 };
  const payload = Buffer.from(JSON.stringify(data)).toString("base64url");
  const signature = createHmac("sha256", env("SECRETS_ENCRYPTION_KEY"))
    .update(`${platform}-artifact-sharing-v1:${payload}`)
    .digest("base64url");
  return `${payload}.${signature}`;
}
