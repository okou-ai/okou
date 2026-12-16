import { getOkouChatThreadId } from "../../lib/okou-env";

export const CALLBACK_PROMPT_PLACEHOLDER =
  "SOMETHING_AGENT_WANT_TO_BE_CALLBACK";

export const CALLBACK_PROMPT_MAX_LENGTH = 200;
export const CALLBACK_PROMPT_GUIDANCE = `Keep callback prompts concise and within ${CALLBACK_PROMPT_MAX_LENGTH} characters to avoid long URLs that are difficult to recognize. Do not include secrets.`;

export function connectorActionCallbackAvailable(): boolean {
  return Boolean(getOkouChatThreadId()?.trim());
}

function serializeCallbackActionUrl(
  actionUrl: URL,
  threadId: string,
  callbackPrompt: string,
): string {
  const finalizedUrl = new URL(actionUrl.toString());
  finalizedUrl.searchParams.delete("threadId");
  finalizedUrl.searchParams.delete("callbackPrompt");
  finalizedUrl.searchParams.append("callbackPrompt", callbackPrompt);
  // End in the UUID so chat autolinking preserves prompt punctuation.
  finalizedUrl.searchParams.append("threadId", threadId);
  return finalizedUrl.toString();
}

export function requireCallbackPrompt(
  callbackPrompt: string | undefined,
): string {
  const normalizedPrompt = callbackPrompt?.trim();
  if (
    normalizedPrompt === undefined ||
    normalizedPrompt === CALLBACK_PROMPT_PLACEHOLDER ||
    normalizedPrompt === "<next step>"
  ) {
    throw new Error(
      "Web Chat actions require --callback-prompt. Describe the task and the next step after approval without including secrets.",
    );
  }
  if (!normalizedPrompt) {
    throw new Error("--callback-prompt cannot be empty");
  }
  if ([...normalizedPrompt].length > CALLBACK_PROMPT_MAX_LENGTH) {
    throw new Error(
      `--callback-prompt is too long. ${CALLBACK_PROMPT_GUIDANCE}`,
    );
  }
  return normalizedPrompt;
}

export function finalizeActionUrl(
  actionUrl: URL,
  callbackPrompt: string | undefined,
  resolveThreadId = getOkouChatThreadId,
): string {
  const threadId = resolveThreadId()?.trim();
  if (!threadId && callbackPrompt === undefined) {
    return actionUrl.toString();
  }
  const normalizedPrompt = requireCallbackPrompt(callbackPrompt);
  if (!threadId) {
    throw new Error(
      "--callback-prompt requires the current web chat and its execution context",
    );
  }
  return serializeCallbackActionUrl(actionUrl, threadId, normalizedPrompt);
}

/** Discovery can list many accounts. Only emit a Chat card after the agent
 * chooses one connector and supplies the next user message. */
export function connectorSetupAction(
  origin: string,
  selector: string,
  connectionId?: string,
  callbackPrompt?: string,
) {
  if (connectorActionCallbackAvailable() && callbackPrompt === undefined) {
    return {
      command: `okou connector search ${selector} --limit 1 --callback-prompt "${CALLBACK_PROMPT_PLACEHOLDER}"`,
    };
  }
  const path = connectionId ? `reconnect/${connectionId}` : "connect";
  return {
    url: finalizeActionUrl(
      new URL(`/connectors/${selector}/${path}`, origin),
      callbackPrompt,
    ),
  };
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

export function printCallbackTurnInstruction(): void {
  console.log("");
  console.log(
    "Return the exact callback URL above verbatim, without rewriting, shortening, reconstructing, or omitting any query parameters. Then end the current turn. When the user completes the action, Okou will automatically start the next round with the callback prompt.",
  );
}
