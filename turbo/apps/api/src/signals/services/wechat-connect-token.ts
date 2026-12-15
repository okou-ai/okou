import { number, object, uuid } from "zod";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { env } from "../../lib/env";
import { signJsonToken, verifyJsonToken } from "../../lib/signed-token";
import { now } from "../../lib/time";

const MAX_AGE_MS = 10 * 60_000;
const DOMAIN_PREFIX = "wechat-reconnect:";
const payloadSchema = object({
  connectionId: uuid(),
  generation: uuid(),
  issuedAt: number().int(),
});

export function buildWechatConnectUrl(
  connectionId: string,
  generation: string,
) {
  const url = new URL(INTEGRATION_SETTINGS_PATHS.wechat, env("APP_URL"));
  url.searchParams.set(
    "token",
    signJsonToken(
      { connectionId, generation, issuedAt: now() },
      { domainPrefix: DOMAIN_PREFIX },
    ),
  );
  return url.toString();
}

export function verifyWechatConnectToken(token: string) {
  const result = verifyJsonToken(token, payloadSchema, {
    domainPrefix: DOMAIN_PREFIX,
  });
  return result &&
    result.issuedAt <= now() + 60_000 &&
    now() - result.issuedAt < MAX_AGE_MS
    ? result
    : null;
}
