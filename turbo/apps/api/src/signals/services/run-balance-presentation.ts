import {
  formatRunBalanceError,
  isProviderBalanceErrorMessage,
} from "@okouai/api-contracts/contracts/run-balance-errors";

function record(value: unknown): Record<string, unknown> | null {
  return typeof value === "object" && value !== null && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null;
}

/** Only marked provider errors are eligible; ordinary assistant text stays verbatim. */
export function publicAssistantBalanceError(
  event: Readonly<Record<string, unknown>>,
  modelProvider: string | null | undefined,
  eventType: unknown = event.type,
): string | undefined {
  if (eventType !== "assistant" || event.is_api_error_message !== true) {
    return undefined;
  }
  const content = record(event.message)?.content;
  if (!Array.isArray(content)) {
    return undefined;
  }
  for (const block of content) {
    const item = record(block);
    if (
      item?.type === "text" &&
      typeof item.text === "string" &&
      isProviderBalanceErrorMessage(item.text, "claude-code")
    ) {
      return formatRunBalanceError({
        failureReason: "provider_insufficient_credits",
        modelProvider,
      });
    }
  }
  return undefined;
}
