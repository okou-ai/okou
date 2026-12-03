import { agentPhoneSendRateLimitSchema } from "@okouai/api-contracts/contracts/integrations-agentphone";

export function readAgentPhoneRateLimit(body: unknown) {
  const parsed = agentPhoneSendRateLimitSchema.safeParse(body);
  if (parsed.success) {
    return parsed.data;
  }
  // A proxy can return its own 429 without an API delivery envelope.
  return {
    acceptedMessages: [],
    delivery: "unknown" as const,
    error: {
      code: "RATE_LIMITED",
      message:
        "The send request was rate limited. Wait before sending again. Delivery is unconfirmed. Do not resend automatically.",
      retryAfterSeconds: undefined,
    },
  };
}
