import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { getOkouChatThreadId } from "../../lib/okou-env";

export const CALLBACK_PROMPT_PLACEHOLDER =
  "SOMETHING_AGENT_WANT_TO_BE_CALLBACK";

export const CALLBACK_PROMPT_MAX_LENGTH = 200;
export const CALLBACK_PROMPT_GUIDANCE = `Web Chat uses the callback as the next user message. It describes the next step in the user's language and voice, up to ${CALLBACK_PROMPT_MAX_LENGTH} characters. It is visible in chat history.`;

export function connectorActionCallbackAvailable(): boolean {
  return Boolean(getOkouChatThreadId()?.trim());
}

export function resolveActionCallback(
  callbackPrompt: string | undefined,
  resolveThreadId = getOkouChatThreadId,
) {
  const threadId = resolveThreadId()?.trim();
  if (
    threadId &&
    (callbackPrompt === undefined ||
      callbackPrompt.trim() === CALLBACK_PROMPT_PLACEHOLDER ||
      callbackPrompt.trim() === "<next step>")
  ) {
    throw new Error(
      "Web Chat actions require --callback-prompt. The next user message describes what to do after approval and is visible in chat history.",
    );
  }
  if (callbackPrompt === undefined) {
    return undefined;
  }

  const normalizedPrompt = callbackPrompt.trim();
  if (!normalizedPrompt) {
    throw new Error("--callback-prompt cannot be empty");
  }
  if ([...normalizedPrompt].length > CALLBACK_PROMPT_MAX_LENGTH) {
    throw new Error(
      `--callback-prompt is too long. Keep the next step concise and within ${CALLBACK_PROMPT_MAX_LENGTH} characters. Do not include secrets.`,
    );
  }

  if (!threadId) {
    throw new Error(
      "--callback-prompt requires the current web chat and its execution context",
    );
  }
  return { threadId, prompt: normalizedPrompt };
}

/** A diagnostic never mints requests for an unselected list of connectors. */
export function connectorSetupAction(
  _origin: string,
  selector: string,
  _connectionId?: string,
): { command: string; url?: undefined } | { command?: undefined; url: string } {
  const callback = connectorActionCallbackAvailable()
    ? ` --callback-prompt "${CALLBACK_PROMPT_PLACEHOLDER}"`
    : "";
  return { command: `okou connector search ${selector} --limit 1${callback}` };
}
export async function connectorSetupLink(
  origin: string,
  selector: string,
  connectionId?: string,
  callbackPrompt?: string,
  approval?: ApprovalPresentation,
) {
  if (connectorActionCallbackAvailable() && callbackPrompt === undefined)
    return connectorSetupAction(origin, selector, connectionId);
  const callback = resolveActionCallback(callbackPrompt);
  const url = await requestChatAction(
    {
      actionType: "connector.connect",
      arguments: { connectorSlug: selector, connectionId },
    },
    callback?.prompt,
    approval,
  );
  return { url };
}
export function printConnectorSetup(
  label: string,
  action: ReturnType<typeof connectorSetupAction>,
): void {
  console.log(
    action.command
      ? `${label}: ${action.command}`
      : `[${label}](${action.url})`,
  );
}
