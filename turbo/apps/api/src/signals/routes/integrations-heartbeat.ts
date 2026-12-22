import { integrationsHeartbeatContract } from "@okouai/api-contracts/contracts/integrations-heartbeat";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";

import { logger } from "../../lib/log";
import { authorization$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import { db$ } from "../external/db";
import { sendChatAction } from "../external/telegram-client";
import {
  getOfficialTelegramBotConfig,
  isOfficialTelegramBotId,
} from "../external/telegram-official";
import type { RouteEntry } from "../route-entry";
import { createAgentPhoneQueuedDelivery } from "../services/agentphone-queued-launch-context.service";
import { sendAgentPhoneRunTyping } from "../services/agentphone-run-typing.service";
import { loadDiscordDeliveryTarget$ } from "../services/discord-queued-launch-context.service";
import { scheduleDiscordRunTyping$ } from "../services/discord-run-typing.service";
import { createTelegramQueuedDelivery } from "../services/telegram-queued-launch-context.service";
import { loadWechatQueuedDelivery$ } from "../services/wechat-context.service";
import { reconcileWechatThreadTyping$ } from "../services/wechat-thread-typing.service";
import { tapError } from "../utils";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";

const L = logger("integrations:heartbeat");
const ACTIVE_RUN_STATUSES = ["pending", "running"] as const;

const body$ = bodyResultOf(integrationsHeartbeatContract.send);
const params$ = pathParamsOf(integrationsHeartbeatContract.send);

function heartbeatResponse(active: boolean) {
  return {
    status: 200 as const,
    body: { ok: true as const, active },
  };
}

const refreshIntegrationHeartbeat$ = command(
  async (
    { get, set },
    args: {
      readonly type: "telegram" | "agentphone" | "wechat" | "discord";
      readonly runId: string;
      readonly chatThreadId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly contextId: string | null;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const source = {
      eventId: args.runId,
      chatThreadId: args.chatThreadId,
      orgId: args.orgId,
      userId: args.userId,
      ...(args.contextId ? { contextId: args.contextId } : {}),
    };
    switch (args.type) {
      case "telegram": {
        const target = await get(createTelegramQueuedDelivery(source));
        signal.throwIfAborted();
        if (!target || !isOfficialTelegramBotId(target.installationId)) {
          return false;
        }
        const config = getOfficialTelegramBotConfig();
        if (config.botToken) {
          const botToken = config.botToken;
          waitUntil(
            "send_telegram_typing",
            tapError(sendChatAction(botToken, target.chatId), (error) => {
              L.debug("Failed to refresh Telegram typing from heartbeat", {
                runId: args.runId,
                error,
              });
            }),
          );
        }
        return true;
      }
      case "agentphone": {
        const target = await get(createAgentPhoneQueuedDelivery(source));
        signal.throwIfAborted();
        if (
          !target ||
          (target.channel !== "imessage" && target.channel !== "whatsapp") ||
          !target.conversationId
        ) {
          return false;
        }
        const conversationId = target.conversationId;
        const backgroundSignal = new AbortController().signal;
        waitUntil(
          "send_agentphone_typing",
          tapError(
            sendAgentPhoneRunTyping(
              {
                conversationId,
                phase: "refresh",
                runId: args.runId,
              },
              backgroundSignal,
            ),
            (error) => {
              L.debug("Failed to refresh AgentPhone typing from heartbeat", {
                runId: args.runId,
                error,
              });
            },
          ),
        );
        return true;
      }
      case "wechat": {
        const target = await set(loadWechatQueuedDelivery$, source, signal);
        signal.throwIfAborted();
        if (!target) {
          return false;
        }
        waitUntil(
          "reconcile_wechat_typing",
          set(
            reconcileWechatThreadTyping$,
            { chatThreadId: args.chatThreadId, target },
            new AbortController().signal,
          ),
        );
        return true;
      }
      case "discord": {
        const target = await set(loadDiscordDeliveryTarget$, source, signal);
        signal.throwIfAborted();
        if (!target) {
          return false;
        }
        set(scheduleDiscordRunTyping$, {
          runId: args.runId,
          chatThreadId: args.chatThreadId,
          target,
        });
        return true;
      }
    }
  },
);

const integrationHeartbeat$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const bodyResult = await get(body$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const body = bodyResult.data;
    const auth = getSandboxAuthForRun(body.runId, get(authorization$));
    if (!auth) {
      return unauthorizedRunMismatch;
    }

    const params = get(params$);

    // Deliberately read-only on active_agent_runs: integration typing heartbeats
    // are decoupled from sandbox liveness and must never touch last_heartbeat_at.
    const [activeEvent] = await get(db$)
      .select({
        chatThreadId: chatEvents.chatThreadId,
        contextType: chatEvents.contextType,
        contextId: chatEvents.contextId,
      })
      .from(activeAgentRuns)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.id, activeAgentRuns.runId),
          eq(chatEvents.chatThreadId, activeAgentRuns.chatThreadId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, body.runId),
          eq(activeAgentRuns.userId, auth.userId),
          eq(activeAgentRuns.orgId, auth.orgId),
          inArray(activeAgentRuns.status, ACTIVE_RUN_STATUSES),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (!activeEvent || activeEvent.contextType !== params.type) {
      return heartbeatResponse(false);
    }

    const active = await set(
      refreshIntegrationHeartbeat$,
      {
        type: params.type,
        runId: body.runId,
        chatThreadId: activeEvent.chatThreadId,
        orgId: auth.orgId,
        userId: auth.userId,
        contextId: activeEvent.contextId,
      },
      signal,
    );
    return heartbeatResponse(active);
  },
);

export const integrationsHeartbeatRoutes: readonly RouteEntry[] = [
  {
    route: integrationsHeartbeatContract.send,
    handler: integrationHeartbeat$,
  },
];
