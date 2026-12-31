import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { uuid } from "zod";
import type { UserPermissionGrantBatchItem } from "@okouai/api-contracts/validators/user-permission-grants";
import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import { getOkouChatThreadId } from "../../lib/okou-env";

import { resolveActionCallback } from "./action-url";

const chatThreadIdSchema = uuid();

export function currentPermissionCallbackThread(): string | undefined {
  const thread = chatThreadIdSchema.safeParse(getOkouChatThreadId()?.trim());
  return thread.success && decodeSandboxTokenPayload()?.runId
    ? thread.data
    : undefined;
}

export async function permissionActionUrl(
  items: UserPermissionGrantBatchItem[],
  callbackPrompt: string | undefined,
  approval?: ApprovalPresentation,
) {
  const callback = resolveActionCallback(
    callbackPrompt,
    currentPermissionCallbackThread,
  );
  return requestChatAction(
    { actionType: "connector.permission", arguments: { items } },
    callback?.prompt,
    approval,
  );
}
