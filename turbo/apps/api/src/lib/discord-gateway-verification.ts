import {
  DISCORD_GATEWAY_MAX_CLOCK_SKEW_SECONDS,
  discordGatewaySigningPayload,
} from "@okouai/api-contracts/contracts/discord-gateway";
import { verifyTimestampedHmacHex } from "./signed-token";

export function verifyDiscordGatewaySignature(args: {
  readonly secret: string;
  readonly timestamp: string | null;
  readonly signature: string | null;
  readonly body: string;
}): boolean {
  return verifyTimestampedHmacHex({
    ...args,
    maxSkewSeconds: DISCORD_GATEWAY_MAX_CLOCK_SKEW_SECONDS,
    payload: discordGatewaySigningPayload,
    caseInsensitiveHex: true,
  });
}
