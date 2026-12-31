import {
  chatActionsContract,
  type ApprovalPresentation,
  type ChatAction,
} from "@okouai/api-contracts/contracts/chat-actions";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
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

// A sandbox can outlive the API release that started it. Only include the
// optional key when the target API advertises it. Never replay an approval.
export async function approvalFields(
  presentation?: ApprovalPresentation,
): Promise<{ presentation?: ApprovalPresentation }> {
  if (!presentation) return {};
  const switches = initClient(featureSwitchesContract, await getClientConfig());
  const result = await switches.enabled({});
  if (result.status !== 200) {
    handleError(result, "Cannot check approval presentation availability");
  }
  return result.body.enabled.includes(FeatureSwitchKey.ApprovalPresentation)
    ? { presentation }
    : {};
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
      ...(await approvalFields(presentation)),
      ...(resumePrompt ? { resumePrompt } : {}),
    },
  });
  if (result.status !== 201) handleError(result, "Cannot create approval");
  return trustedActionUrl(result.body.url, result.body.actionId);
}
