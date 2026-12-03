import { PhoneSendDeliveryError } from "../../lib/api/domains/integrations-phone";

export function renderPhoneSendError(
  error: unknown,
  options: { json?: boolean },
  integration: "phone" | "sms" | "imessage",
): boolean {
  if (!(error instanceof PhoneSendDeliveryError) || !options.json) {
    return false;
  }
  console.log(
    JSON.stringify({
      integration,
      messages: (error.result.acceptedMessages ?? []).map(({ id }) => {
        return {
          id,
          url: null,
        };
      }),
      delivery: error.result.delivery,
      error: { ...error.result.error, status: error.status },
    }),
  );
  return true;
}
