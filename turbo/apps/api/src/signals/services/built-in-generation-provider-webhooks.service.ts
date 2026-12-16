import { Buffer } from "node:buffer";
import { createHmac, timingSafeEqual } from "node:crypto";

import { apiBackendUrl } from "../../lib/api-backend-url";
import { env } from "../../lib/env";

function webhookTokenPayload(args: {
  readonly generationId: string;
  readonly visualKey: string | undefined;
}): string {
  return ["fal", args.generationId, args.visualKey ?? ""].join(":");
}

function signBuiltInGenerationProviderWebhookToken(args: {
  readonly generationId: string;
  readonly visualKey?: string;
}): string {
  return createHmac("sha256", env("SECRETS_ENCRYPTION_KEY"))
    .update(
      webhookTokenPayload({
        generationId: args.generationId,
        visualKey: args.visualKey,
      }),
    )
    .digest("hex");
}

export function verifyBuiltInGenerationProviderWebhookToken(args: {
  readonly generationId: string;
  readonly visualKey: string | undefined;
  readonly token: string;
}): boolean {
  const expected = signBuiltInGenerationProviderWebhookToken({
    generationId: args.generationId,
    visualKey: args.visualKey,
  });
  const actual = Buffer.from(args.token);
  const expectedBuffer = Buffer.from(expected);
  if (actual.length !== expectedBuffer.length) {
    return false;
  }
  return timingSafeEqual(actual, expectedBuffer);
}

export function falBuiltInGenerationWebhookUrl(args: {
  readonly generationId: string;
}): string {
  const baseUrl = new URL(
    `/api/webhooks/built-in-generations/fal/${args.generationId}`,
    env("FAL_WEBHOOK_BASE_URL") ?? apiBackendUrl(),
  );
  baseUrl.searchParams.set(
    "token",
    signBuiltInGenerationProviderWebhookToken({
      generationId: args.generationId,
    }),
  );
  return baseUrl.toString();
}
