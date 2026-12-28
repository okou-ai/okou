import { command } from "ccstate";
import { integrationsSlackMessageContract } from "@okouai/api-contracts/contracts/integrations";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { httpError } from "../../lib/error";
import { resolveSlackMessageSendFooter$ } from "../services/slack-message-context.service";
import { resolveSlackWriteTarget$ } from "../services/slack-write-access.service";
import { buildSlackMessageBlocks } from "../../lib/slack-blocks";
import type { RouteEntry } from "../route-entry";

const sendMessageInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(
    bodyResultOf(integrationsSlackMessageContract.sendMessage),
  );
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const body = bodyResult.data;

  const target = await set(
    resolveSlackWriteTarget$,
    {
      runId: "runId" in auth ? auth.runId : undefined,
      userId: auth.userId,
      orgId: auth.orgId,
      channel: body.channel,
      threadTs: body.threadTs,
      user: body.user,
    },
    signal,
  );
  if ("status" in target) {
    return target;
  }
  const targetChannel = target.channelId;
  const footerText = await set(resolveSlackMessageSendFooter$, target, signal);
  signal.throwIfAborted();

  const message = buildSlackMessageBlocks(body, footerText);
  if ("error" in message) {
    return httpError(400, "SLACK_ERROR", message.error);
  }

  const result = await target.client.postMessage(
    targetChannel,
    body.text ?? "",
    {
      threadTs: body.threadTs,
      blocks: message.blocks,
    },
  );
  signal.throwIfAborted();
  if (result.kind === "slack_error") {
    const detail = result.detail ? ` (${result.detail})` : "";
    return httpError(
      400,
      "SLACK_ERROR",
      `Slack API error: ${result.error}${detail}`,
    );
  }

  return {
    status: 200 as const,
    body: {
      ok: true as const,
      ts: result.ts,
      channel: result.channel,
    },
  };
});

const slackWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

export const integrationsSlackMessageRoutes: readonly RouteEntry[] = [
  {
    route: integrationsSlackMessageContract.sendMessage,
    handler: authRoute(slackWriteAuth, sendMessageInner$),
  },
];
