import { feishuRunSource } from "../services/feishu-run-source.service";
import { defaultFeishuInstallationFilter } from "../services/feishu-installation-selection";
import { feishuRequestPlatform$ } from "../context/feishu-platform";
import { FEISHU_PLATFORMS } from "@okouai/core/feishu-platform";
import { command, computed } from "ccstate";
import { and, eq, isNotNull } from "drizzle-orm";
import {
  integrationsFeishuMessageContract,
  integrationsLarkMessageContract,
} from "@okouai/api-contracts/contracts/integrations";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import {
  FeishuApiError,
  type FeishuOutboundMessage,
  type FeishuSentMessage,
} from "../external/feishu-client";
import { db$ } from "../external/db";
import { deliverFeishuMessage$ } from "../services/feishu-message-delivery.service";
import type { RouteEntry } from "../route-entry";
import { settle } from "../utils";
import { requireFeishuConversationAccess$ } from "../services/feishu-conversation-access.service";
import { resolveFeishuMessageSendFooter$ } from "../services/integration-message-send-presentation.service";
import { appendFeishuCardFooter } from "../../lib/integration-message-card-footer";
import { appendIntegrationMessageFooter } from "../../lib/integration-message-footer";

function apiError(
  status: 400 | 403 | 404 | 502,
  code: "BAD_REQUEST" | "FEISHU_ERROR" | "NOT_FOUND",
  message: string,
) {
  return {
    status,
    body: { error: { code, message } },
  } as const;
}

const messageBody$ = bodyResultOf(
  integrationsFeishuMessageContract.sendMessage,
);
const messageInstallations$ = computed(async (get) => {
  const parsed = await get(messageBody$);
  if (!parsed.ok) {
    return [];
  }
  const body = parsed.data;
  const auth = get(organizationAuthContext$);
  const source = await get(
    feishuRunSource({
      ...auth,
      platform: get(feishuRequestPlatform$),
      installationId: body.installationId,
      chat: body.chat,
      user: body.user,
    }),
  );
  if (source) {
    return [{ id: source.id }];
  }
  return await get(db$)
    .select({ id: feishuOrgInstallations.id })
    .from(feishuOrgInstallations)
    .where(
      and(
        eq(feishuOrgInstallations.orgId, auth.orgId),
        eq(feishuOrgInstallations.platform, get(feishuRequestPlatform$)),
        isNotNull(feishuOrgInstallations.setupCompletedAt),
        ...(body.installationId
          ? [eq(feishuOrgInstallations.id, body.installationId)]
          : [
              defaultFeishuInstallationFilter(
                auth.orgId,
                get(feishuRequestPlatform$),
              ),
            ]),
      ),
    )
    .limit(2);
});

const sendMessage$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(messageBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const body = bodyResult.data;
  const platformName = FEISHU_PLATFORMS[get(feishuRequestPlatform$)].name;
  const installations = await get(messageInstallations$);
  signal.throwIfAborted();
  const installation = installations[0];
  if (!installation) {
    return apiError(
      404,
      "NOT_FOUND",
      body.installationId
        ? `${platformName} installation not found`
        : `No ${platformName} installation found for this organization`,
    );
  }
  if (!body.installationId && installations.length > 1) {
    return apiError(
      400,
      "BAD_REQUEST",
      `Multiple ${platformName} installations are available. Specify installationId.`,
    );
  }

  const access = await settle(
    set(
      requireFeishuConversationAccess$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        runId: "runId" in auth ? auth.runId : undefined,
        installationId: installation.id,
        user: body.user,
        chat: body.chat,
        messageId: body.replyToMessageId,
        write: true,
      },
      signal,
    ),
    signal,
  );
  if (!access.ok) {
    if (access.error instanceof FeishuApiError) {
      return apiError(
        access.error.routeStatus,
        "FEISHU_ERROR",
        access.error.message,
      );
    }
    throw access.error;
  }
  const userOpenId = access.value;
  const footerText = await set(
    resolveFeishuMessageSendFooter$,
    {
      installationId: installation.id,
      format: body.card ? "card" : "text",
    },
    signal,
  );
  const message: FeishuOutboundMessage = body.card
    ? {
        msgType: "interactive",
        content: appendFeishuCardFooter(body.card, footerText),
      }
    : {
        msgType: "text",
        content: {
          text: appendIntegrationMessageFooter(body.text, footerText),
        },
      };
  const receiveId = userOpenId ?? body.chat;
  let delivery: Promise<FeishuSentMessage>;
  if (body.replyToMessageId) {
    delivery = set(
      deliverFeishuMessage$,
      {
        kind: "reply",
        installationId: installation.id,
        messageId: body.replyToMessageId,
        message,
        replyInThread: body.replyInThread,
      },
      signal,
    );
  } else if (receiveId) {
    delivery = set(
      deliverFeishuMessage$,
      {
        kind: "send",
        installationId: installation.id,
        receiveIdType: userOpenId ? "open_id" : "chat_id",
        receiveId,
        message,
      },
      signal,
    );
  } else {
    return apiError(
      400,
      "BAD_REQUEST",
      `A ${platformName} message target is required`,
    );
  }
  const sent = await settle(delivery, signal);
  if (!sent.ok) {
    if (sent.error instanceof FeishuApiError) {
      return apiError(
        sent.error.routeStatus,
        "FEISHU_ERROR",
        `${platformName} API error: ${sent.error.message}`,
      );
    }
    throw sent.error;
  }
  return {
    status: 200 as const,
    body: {
      ok: true as const,
      messageId: sent.value.messageId,
      chatId: sent.value.chatId,
    },
  };
});

export const integrationsFeishuMessageRoutes: readonly RouteEntry[] = [
  {
    route: integrationsFeishuMessageContract.sendMessage,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "feishu:write",
      },
      sendMessage$,
    ),
  },
  {
    route: integrationsLarkMessageContract.sendMessage,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        requiredCapability: "lark:write",
      },
      sendMessage$,
    ),
  },
];
