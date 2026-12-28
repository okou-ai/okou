import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { number, object, string, url, uuid } from "zod";

import {
  isTimestampWithinSeconds,
  signJsonToken,
  verifyJsonToken,
} from "../../lib/signed-token";
import { now } from "../../lib/time";
import { feishuAppCallbackUrl, feishuOAuthConnectUrl } from "./feishu-config";

const CONNECT_STATE_MAX_AGE_SECONDS = 10 * 60;

const connectStateSchema = object({
  installationId: uuid(),
  orgId: string().min(1),
  userId: string().min(1),
  redirectUri: url(),
  timestamp: number().int(),
});

export function verifyFeishuOAuthConnectState(state: string) {
  const parsed = verifyJsonToken(state, connectStateSchema);
  return parsed &&
    isTimestampWithinSeconds(parsed.timestamp, CONNECT_STATE_MAX_AGE_SECONDS)
    ? parsed
    : null;
}

export function buildFeishuOAuthConnectUrl(args: {
  readonly platform?: FeishuPlatform;
  readonly installationId: string;
  readonly orgId: string;
  readonly userId: string;
}): string {
  return feishuOAuthConnectUrl(
    signJsonToken({
      ...args,
      redirectUri: feishuAppCallbackUrl(args.platform),
      timestamp: Math.floor(now() / 1000),
    }),
  );
}
