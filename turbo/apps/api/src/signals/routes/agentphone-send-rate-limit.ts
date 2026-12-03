import { command } from "ccstate";
import { setResHeader$ } from "../context/hono";
import { isAgentPhoneApiError } from "../external/agentphone-client";

export const agentPhoneRateLimitResponse$ = command(
  (
    { set },
    cause: unknown,
    acceptedMessages: readonly { id: string }[] = [],
  ) => {
    if (!isAgentPhoneApiError(cause) || cause.status !== 429) {
      return undefined;
    }
    const { retryAfterSeconds } = cause;
    if (retryAfterSeconds !== undefined) {
      set(setResHeader$, "Retry-After", String(retryAfterSeconds));
    }
    const advice =
      retryAfterSeconds === undefined
        ? "Wait before sending again."
        : `Wait ${retryAfterSeconds} seconds before sending again.`;
    const receipts = acceptedMessages
      .map(({ id }) => {
        return id;
      })
      .join(", ");
    return {
      status: 429 as const,
      body: {
        delivery: "unknown" as const,
        acceptedMessages,
        error: {
          code: "AGENTPHONE_RATE_LIMITED",
          message: `Sending is temporarily rate limited. ${advice} Delivery of this part is unconfirmed. Do not resend automatically.${receipts ? ` The provider already accepted ${receipts}. Do not resend accepted parts.` : ""}`,
          ...(retryAfterSeconds !== undefined && { retryAfterSeconds }),
        },
      },
    };
  },
);
