import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import {
  literal,
  number,
  object,
  string,
  url,
  uuid,
  type infer as zInfer,
} from "zod";

import {
  isTimestampWithinSeconds,
  signJsonToken,
  verifyJsonToken,
} from "../../lib/signed-token";
import { now } from "../../lib/time";
import {
  feishuOAuthAppCallbackUrl,
  feishuOAuthConnectUrl,
} from "./feishu-config";

const FEISHU_OAUTH_STATE_MAX_AGE_SECONDS = 10 * 60;

const feishuOAuthStateSchema = object({
  installationId: uuid(),
  orgId: string().min(1),
  userId: string().min(1),
  callbackTarget: literal("app").optional(),
  oauthRedirectTarget: literal("app").optional(),
  redirectUri: url(),
  timestamp: number().int(),
});

export type FeishuOAuthState = zInfer<typeof feishuOAuthStateSchema>;

export function verifyFeishuOAuthState(state: string): FeishuOAuthState | null {
  const parsed = verifyJsonToken(state, feishuOAuthStateSchema);
  return parsed &&
    isTimestampWithinSeconds(
      parsed.timestamp,
      FEISHU_OAUTH_STATE_MAX_AGE_SECONDS,
    )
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
      redirectUri: feishuOAuthAppCallbackUrl(args.platform),
      timestamp: Math.floor(now() / 1000),
    }),
  );
}
