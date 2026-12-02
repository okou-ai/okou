import { isRunBoundConnectorContext } from "../connector/run-account-context";
import { getOkouChatThreadId } from "../../lib/okou-env";
import type { MailProvider } from "@okouai/api-contracts/contracts/mail";

export const MAIL_CONNECTOR_SLUG_BY_PROVIDER = {
  gmail: "gmail",
  outlook: "outlook-mail",
} as const;

export function parseMailProvider(value: string): MailProvider {
  if (value === "gmail" || value === "outlook") {
    return value;
  }
  throw new Error(`Unsupported mail provider: ${value}`, {
    cause: new Error("Use gmail or outlook"),
  });
}

export function currentChatThreadId(): string {
  const threadId = getOkouChatThreadId()?.trim();
  if (!threadId) {
    throw new Error("OKOU_CHAT_THREAD_ID is not set", {
      cause: new Error("Run this command from a web chat thread"),
    });
  }
  return threadId;
}

export function requireMailRunContext(): void {
  if (!isRunBoundConnectorContext()) {
    throw new Error("The current Run execution context is unavailable", {
      cause: new Error("Run this command from an active Okou Run"),
    });
  }
}
