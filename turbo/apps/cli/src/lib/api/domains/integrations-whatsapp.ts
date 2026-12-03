import { readAgentPhoneRateLimit } from "./agentphone-rate-limit";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { integrationsWhatsappContract } from "@okouai/api-contracts/contracts/integrations-whatsapp";
import {
  ApiRequestError,
  getClientConfig,
  handleError,
} from "../core/client-factory";

export class WhatsappMessageSendError extends ApiRequestError {
  constructor(
    message: string,
    code: string,
    status: number,
    readonly acceptedMessages: readonly { id: string }[],
    readonly delivery: "failed" | "unknown",
    readonly retryAfterSeconds?: number,
  ) {
    super(message, code, status);
  }
}

export async function sendWhatsappMessage(
  text: string,
  taskCompleted?: boolean,
) {
  const client = initClient(
    integrationsWhatsappContract,
    await getClientConfig(),
  );
  const result = await client.sendMessage({
    headers: {},
    body: { text, ...(taskCompleted ? { taskCompleted: true } : {}) },
  });
  if (result.status === 200) {
    return result.body;
  }
  if (result.status === 429) {
    const outcome = readAgentPhoneRateLimit(result.body);
    throw new WhatsappMessageSendError(
      outcome.error.message,
      outcome.error.code,
      result.status,
      outcome.acceptedMessages,
      outcome.delivery,
      outcome.error.retryAfterSeconds,
    );
  }
  if (result.status === 400 || result.status === 502) {
    throw new WhatsappMessageSendError(
      result.body.error.message,
      result.body.error.code,
      result.status,
      result.body.acceptedMessages ?? [],
      result.body.delivery ?? "unknown",
    );
  }
  handleError(result, "Failed to send WhatsApp message");
}
