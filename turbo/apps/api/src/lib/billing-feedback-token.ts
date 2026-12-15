import { number, object, string } from "zod";
import { env } from "./env";
import { signJsonToken, verifyJsonToken } from "./signed-token";
import { now } from "./time";

const offerSchema = object({
  orgId: string().min(1),
  userId: string().min(1),
  environment: string(),
  expiresAt: number().int(),
});

export function signBillingFeedbackOffer(identity: {
  readonly orgId: string;
  readonly userId: string;
}): string | null {
  const secret = env("BILLING_FEEDBACK_WEBHOOK_SECRET");
  if (!secret) {
    return null;
  }
  return signJsonToken(
    {
      ...identity,
      environment: env("ENV"),
      expiresAt: now() + 24 * 60 * 60 * 1000,
    },
    { secret },
  );
}

export function verifyBillingFeedbackOffer(token: string): {
  readonly orgId: string;
  readonly userId: string;
} | null {
  const secret = env("BILLING_FEEDBACK_WEBHOOK_SECRET");
  const offer = secret ? verifyJsonToken(token, offerSchema, { secret }) : null;
  return offer && offer.environment === env("ENV") && offer.expiresAt > now()
    ? offer
    : null;
}
