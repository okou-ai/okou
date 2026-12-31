import { isRunBoundConnectorContext } from "../connector/run-account-context";
import { getOkouChatThreadId } from "../../lib/okou-env";
import type {
  LinkMailDraftInput,
  MailProvider,
} from "@okouai/api-contracts/contracts/mail";
import { uuid } from "zod";

export const MAIL_CONNECTOR_SLUG_BY_PROVIDER = {
  gmail: "gmail",
  outlook: "outlook-mail",
} as const;

export const MAIL_REVIEW_URL_HELP =
  "Return the exact /actions/ URL printed by the command on its own line.";

export const GMAIL_CONNECTION_HELP =
  "Exact Gmail connectionId used to create the draft";

export function gmailLinkConnectionId(
  provider: MailProvider | undefined,
  id?: string,
) {
  if (id === undefined) {
    return undefined;
  }
  if (provider !== "gmail" || !uuid().safeParse(id).success) {
    throw new Error(
      "Use --connection-id with a Gmail connection UUID and Gmail draft IDs.",
    );
  }
  return id;
}

export function mailLinkInput(
  threadId: string,
  provider: MailProvider,
  draftId: string,
  connectionId?: string,
): LinkMailDraftInput {
  if (provider === "outlook") {
    return { threadId, provider, outlookMessageId: draftId };
  }
  return connectionId
    ? { threadId, provider, draftId, connectionId }
    : { threadId, gmailDraftId: draftId };
}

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
