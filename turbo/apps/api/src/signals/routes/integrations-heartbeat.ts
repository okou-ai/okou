import { integrationsHeartbeatContract } from "@okouai/api-contracts/contracts/integrations-heartbeat";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { agentRunCallbacks } from "@okouai/db/schema/agent-run-callback";
import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import { object, string } from "zod";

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
import {
  agentPhoneTypingTargetForCallback,
  type AgentPhoneTypingTarget,
} from "../services/agent-event-consumer-agentphone-typing.service";
import {
  telegramTypingTargetForCallback,
  type TelegramTypingTarget,
} from "../services/agent-event-consumer-telegram-typing.service";
import { sendAgentPhoneRunTyping } from "../services/agentphone-run-typing.service";
import {
  discordDeliveryTargetSchema,
  type DiscordDeliveryTarget,
} from "../services/discord-chat-callback-payload";
import { scheduleDiscordRunTyping$ } from "../services/discord-run-typing.service";
import { internalRunCallbackKindForRecord } from "../services/internal-run-callback";
import {
  wechatDeliveryTargetSchema,
  type WechatDeliveryTarget,
} from "../services/wechat-chat-callback-payload";
import { reconcileWechatThreadTyping$ } from "../services/wechat-thread-typing.service";
import { tapError } from "../utils";
import {
  getSandboxAuthForRun,
  unauthorizedRunMismatch,
} from "./agent-webhook-auth";

const L = logger("integrations:heartbeat");
const ACTIVE_RUN_STATUSES = ["pending", "running"] as const;

const wechatHeartbeatPayloadSchema = object({
  threadId: string().min(1),
  wechatDelivery: wechatDeliveryTargetSchema,
});

const discordHeartbeatPayloadSchema = object({
  threadId: string().min(1),
  discordDelivery: discordDeliveryTargetSchema,
});

const body$ = bodyResultOf(integrationsHeartbeatContract.send);
const params$ = pathParamsOf(integrationsHeartbeatContract.send);

interface PendingCallbackRow {
  readonly internalKind: string | null;
  readonly payload: unknown;
  readonly triggerSource: string | null;
}

function heartbeatResponse(active: boolean) {
  return {
    status: 200 as const,
    body: { ok: true as const, active },
  };
}

function refreshTelegramHeartbeat(
  runId: string,
  callbacks: readonly PendingCallbackRow[],
): boolean {
  const targets = new Map<string, TelegramTypingTarget>();
  for (const callback of callbacks) {
    const target = telegramTypingTargetForCallback({
      internalKind: internalRunCallbackKindForRecord(callback),
      payload: callback.payload,
    });
    if (target && isOfficialTelegramBotId(target.installationId)) {
      targets.set(`${target.installationId}:${target.chatId}`, target);
    }
  }
  if (targets.size === 0) {
    return false;
  }
  const config = getOfficialTelegramBotConfig();
  if (config.botToken) {
    const botToken = config.botToken;
    waitUntil(
      tapError(
        (async () => {
          for (const target of targets.values()) {
            await sendChatAction(botToken, target.chatId, "typing");
          }
        })(),
        (error) => {
          L.debug("Failed to refresh Telegram typing from heartbeat", {
            runId,
            error,
          });
        },
      ),
    );
  }
  return true;
}

function refreshAgentPhoneHeartbeat(
  runId: string,
  callbacks: readonly PendingCallbackRow[],
): boolean {
  const targets = new Map<string, AgentPhoneTypingTarget>();
  for (const callback of callbacks) {
    const target = agentPhoneTypingTargetForCallback({
      internalKind: internalRunCallbackKindForRecord(callback),
      payload: callback.payload,
    });
    if (target) {
      targets.set(target.conversationId, target);
    }
  }
  if (targets.size === 0) {
    return false;
  }
  const backgroundSignal = new AbortController().signal;
  waitUntil(
    tapError(
      (async () => {
        for (const target of targets.values()) {
          await sendAgentPhoneRunTyping(
            {
              conversationId: target.conversationId,
              phase: "refresh",
              runId,
            },
            backgroundSignal,
          );
        }
      })(),
      (error) => {
        L.debug("Failed to refresh AgentPhone typing from heartbeat", {
          runId,
          error,
        });
      },
    ),
  );
  return true;
}

function collectWechatTargets(callbacks: readonly PendingCallbackRow[]) {
  const targets = new Map<
    string,
    {
      readonly chatThreadId: string;
      readonly target: WechatDeliveryTarget;
    }
  >();
  for (const callback of callbacks) {
    if (
      callback.triggerSource !== "wechat" ||
      internalRunCallbackKindForRecord(callback) !== "chat"
    ) {
      continue;
    }
    const parsed = wechatHeartbeatPayloadSchema.safeParse(callback.payload);
    if (!parsed.success) {
      continue;
    }
    const key = `${parsed.data.threadId}:${parsed.data.wechatDelivery.connectionId}:${parsed.data.wechatDelivery.contextId}`;
    targets.set(key, {
      chatThreadId: parsed.data.threadId,
      target: parsed.data.wechatDelivery,
    });
  }
  return targets;
}

function collectDiscordTargets(callbacks: readonly PendingCallbackRow[]) {
  const targets = new Map<
    string,
    {
      readonly chatThreadId: string;
      readonly target: DiscordDeliveryTarget;
    }
  >();
  for (const callback of callbacks) {
    if (
      callback.triggerSource !== "discord" ||
      internalRunCallbackKindForRecord(callback) !== "chat"
    ) {
      continue;
    }
    const parsed = discordHeartbeatPayloadSchema.safeParse(callback.payload);
    if (!parsed.success) {
      continue;
    }
    const key = `${parsed.data.threadId}:${parsed.data.discordDelivery.channelId}`;
    targets.set(key, {
      chatThreadId: parsed.data.threadId,
      target: parsed.data.discordDelivery,
    });
  }
  return targets;
}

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
    const callbacks = await get(db$)
      .select({
        internalKind: agentRunCallbacks.internalKind,
        payload: agentRunCallbacks.payload,
        triggerSource: agentRuns.triggerSource,
      })
      .from(agentRunCallbacks)
      .innerJoin(agentRuns, eq(agentRuns.id, agentRunCallbacks.runId))
      .where(
        and(
          eq(agentRunCallbacks.runId, body.runId),
          eq(agentRunCallbacks.status, "pending"),
          eq(agentRuns.userId, auth.userId),
          eq(agentRuns.orgId, auth.orgId),
          inArray(agentRuns.status, ACTIVE_RUN_STATUSES),
        ),
      );
    signal.throwIfAborted();

    if (callbacks.length === 0) {
      return heartbeatResponse(false);
    }

    switch (params.type) {
      case "telegram": {
        return heartbeatResponse(
          refreshTelegramHeartbeat(body.runId, callbacks),
        );
      }
      case "agentphone": {
        return heartbeatResponse(
          refreshAgentPhoneHeartbeat(body.runId, callbacks),
        );
      }
      case "wechat": {
        const targets = collectWechatTargets(callbacks);
        if (targets.size === 0) {
          return heartbeatResponse(false);
        }
        for (const entry of targets.values()) {
          waitUntil(
            set(
              reconcileWechatThreadTyping$,
              entry,
              new AbortController().signal,
            ),
          );
        }
        return heartbeatResponse(true);
      }
      case "discord": {
        const targets = collectDiscordTargets(callbacks);
        if (targets.size === 0) {
          return heartbeatResponse(false);
        }
        for (const entry of targets.values()) {
          set(scheduleDiscordRunTyping$, {
            runId: body.runId,
            chatThreadId: entry.chatThreadId,
            target: entry.target,
          });
        }
        return heartbeatResponse(true);
      }
    }
  },
);

export const integrationsHeartbeatRoutes: readonly RouteEntry[] = [
  {
    route: integrationsHeartbeatContract.send,
    handler: integrationHeartbeat$,
  },
];
