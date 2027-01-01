import {
  chatActionsContract,
  type ApprovalPresentation,
  type ChatAction,
} from "@okouai/api-contracts/contracts/chat-actions";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { uuid } from "zod";
import { getPlatformOrigin } from "../../platform-url";
import { getClientConfig, handleError } from "../core/client-factory";

export async function trustedActionUrl(value: string, expectedId?: string) {
  const origin = await getPlatformOrigin();
  const id = uuid().parse(value.split("/").at(-1));
  if (
    (expectedId !== undefined && expectedId !== id) ||
    value !== origin + "/actions/" + id
  ) {
    throw new Error("Invalid approval URL from server");
  }
  return value;
}

export async function requestChatAction(
  request: ChatAction,
  resumePrompt?: string,
  presentation?: ApprovalPresentation,
) {
  const api = initClient(chatActionsContract, await getClientConfig());
  const result = await api.create({
    body: {
      schemaVersion: 1,
      request,
      ...(presentation ? { presentation } : {}),
      ...(resumePrompt ? { resumePrompt } : {}),
    },
  });
  if (result.status !== 201) handleError(result, "Cannot create approval");
  return trustedActionUrl(result.body.url, result.body.actionId);
}
