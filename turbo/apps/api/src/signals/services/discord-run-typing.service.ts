import { command } from "ccstate";
import { and, eq, gt, inArray } from "drizzle-orm";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { providerResponseCache } from "@okouai/db/schema/provider-response-cache";
import { discordChatThreadRoutes } from "@okouai/db/schema/discord-chat-thread-route";

import { logger } from "../../lib/log";
import { now, nowDate } from "../../lib/time";
import { waitUntil } from "../context/wait-until";
import { db$, writeDb$ } from "../external/db";
import { discordClient } from "../external/discord-client";
import { storeProviderResponse$ } from "../external/provider-response-cache";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { tapError } from "../utils";
import { requireDiscordBinding$ } from "./discord-access.service";
import type { DiscordFailureResponse } from "./discord-api-response";
import type { DiscordDeliveryTarget } from "./discord-chat-callback-payload";
import { discordChatRouteReadPlan } from "./discord-chat-route-access.service";
import { resolveDiscordProviderAccess } from "./discord-provider-access";

const L = logger("DiscordRunTyping");

const ACTIVE_RUN_STATUSES = ["pending", "running"] as const;
/**
 * Typing reuses a destination's Discord permission reads for this long so an
 * active run costs one typing request per refresh instead of the full
 * multi-request check. Only typing reads it; delivery always rechecks.
 */
const TYPING_ACCESS_REUSE_MS = 45_000;

interface TypingContext {
  readonly phase: "admission" | "refresh";
  readonly ingressId?: string;
  readonly admittedAt?: number;
  readonly runId?: string;
}

function recordTypingOutcome(
  context: TypingContext,
  outcome: "sent" | "skipped" | "failed",
  fields: {
    readonly channelId?: string;
    readonly durationMs?: number;
    readonly reason?: string;
    readonly status?: number;
    readonly retryAfterMs?: number;
    readonly global?: boolean;
  },
): void {
  recordSandboxOperation({
    sandboxType: "chat",
    actionType: "discord_typing",
    runId: context.runId,
    durationMs: fields.durationMs ?? 0,
    success: outcome !== "failed",
    dimensions: {
      phase: context.phase,
      outcome,
      ingress_id: context.ingressId,
      ingress_age_ms:
        context.admittedAt === undefined
          ? undefined
          : now() - context.admittedAt,
      channel_id: fields.channelId,
      reason: fields.reason,
      status: fields.status,
      retry_after_ms: fields.retryAfterMs,
      global: fields.global,
    },
  });
}

const GLOBAL_LIMIT_KEY = "discord-typing-limit:global";

function channelLimitKey(channelId: string): string {
  return `discord-typing-limit:channel:${channelId}`;
}

/** Discord's `retry_after` deadlines hold for every request, not just one. */
const typingRateLimited$ = command(
  async (
    { get },
    channelId: string,
    context: TypingContext,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const limits = await get(db$)
      .select({ key: providerResponseCache.key })
      .from(providerResponseCache)
      .where(
        and(
          inArray(providerResponseCache.key, [
            GLOBAL_LIMIT_KEY,
            channelLimitKey(channelId),
          ]),
          gt(providerResponseCache.expiresAt, nowDate()),
        ),
      );
    signal.throwIfAborted();
    if (limits.length === 0) {
      return false;
    }
    recordTypingOutcome(context, "skipped", {
      channelId,
      reason: limits.some(({ key }) => {
        return key === GLOBAL_LIMIT_KEY;
      })
        ? "global_rate_limit"
        : "rate_limit",
    });
    return true;
  },
);

const holdTyping$ = command(
  async (
    { set },
    key: string,
    durationMs: number,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      storeProviderResponse$,
      { key, value: {}, expiresAt: new Date(now() + durationMs) },
      signal,
    );
  },
);

/** The caller has just checked the rate limits. */
const sendTyping$ = command(
  async (
    { set },
    args: {
      readonly botToken: string;
      readonly channelId: string;
      readonly routeId?: string;
    },
    context: TypingContext,
    signal: AbortSignal,
  ): Promise<void> => {
    const startedAt = now();
    const result = await discordClient.sendDiscordTyping(
      { botToken: args.botToken, channelId: args.channelId },
      signal,
    );
    const durationMs = now() - startedAt;
    if (result.kind === "ok") {
      recordTypingOutcome(context, "sent", {
        channelId: args.channelId,
        durationMs,
      });
      return;
    }
    recordTypingOutcome(context, "failed", {
      channelId: args.channelId,
      durationMs,
      status: result.status,
      ...(result.kind === "discord-error"
        ? { retryAfterMs: result.retryAfterMs, global: result.global }
        : {}),
    });
    L.warn("Discord typing indicator was not sent", {
      ...context,
      channelId: args.channelId,
      duration_ms: durationMs,
      status: result.status,
    });
    if (result.kind === "discord-error" && result.retryAfterMs !== undefined) {
      await set(
        holdTyping$,
        result.global ? GLOBAL_LIMIT_KEY : channelLimitKey(args.channelId),
        result.retryAfterMs,
        signal,
      );
    }
    if (result.kind === "unavailable" && args.routeId !== undefined) {
      await set(writeDb$)
        .update(discordChatThreadRoutes)
        .set({ typingAccessKey: null, typingAccessUntil: null })
        .where(eq(discordChatThreadRoutes.id, args.routeId));
      signal.throwIfAborted();
    }
  },
);

function scheduleTyping(
  work: Promise<void>,
  context: TypingContext,
  channelId: string,
): void {
  const startedAt = now();
  // Status is cosmetic: it must never delay or fail admission or delivery.
  waitUntil(
    "send_discord_typing",
    tapError(work, (error) => {
      recordTypingOutcome(context, "failed", {
        channelId,
        durationMs: now() - startedAt,
        reason: "refresh_failed",
      });
      L.warn("Failed to refresh Discord typing indicator", {
        ...context,
        channelId,
        duration_ms: now() - startedAt,
        error,
      });
    }),
  );
}

/** Admission has just fenced write access to the destination with this token. */
export const scheduleDiscordAdmissionTyping$ = command(
  (
    { set },
    args: {
      readonly botToken: string;
      readonly channelId: string;
      readonly ingressId: string;
      readonly admittedAt: Date;
    },
  ): void => {
    const backgroundSignal = new AbortController().signal;
    const context = {
      phase: "admission",
      ingressId: args.ingressId,
      admittedAt: args.admittedAt.getTime(),
    } as const;
    const sendUnlessLimited = async () => {
      const limited = await set(
        typingRateLimited$,
        args.channelId,
        context,
        backgroundSignal,
      );
      if (!limited) {
        await set(sendTyping$, args, context, backgroundSignal);
      }
    };
    scheduleTyping(sendUnlessLimited(), context, args.channelId);
  },
);

/** Returns null when access is gone; throws when the failure is transient. */
const typingAccessDenied$ = command(
  async (
    { set },
    response: DiscordFailureResponse,
    fields: {
      readonly runId: string;
      readonly channelId: string;
      readonly reason: "binding_unavailable" | "provider_access_unavailable";
    },
    signal: AbortSignal,
  ): Promise<null> => {
    if (response.status === 429) {
      // Any rate limit typing sees pauses all typing; status must yield first.
      await set(
        holdTyping$,
        GLOBAL_LIMIT_KEY,
        (response.body.error.retryAfterSeconds ?? 1) * 1000,
        signal,
      );
    }
    if (response.status === 403 || response.status === 404) {
      recordTypingOutcome(
        { phase: "refresh", runId: fields.runId },
        "skipped",
        {
          channelId: fields.channelId,
          reason: fields.reason,
          status: response.status,
        },
      );
      return null;
    }
    throw new Error(`Discord typing access check failed: ${response.status}`);
  },
);

/**
 * The route, feature, binding and membership checks run on every refresh.
 * Discord permission reads are reused for typing only, within a short window.
 */
const currentTypingAccess$ = command(
  async (
    { get, set },
    args: {
      readonly runId: string;
      readonly chatThreadId: string;
      readonly orgId: string;
      readonly userId: string;
      readonly target: DiscordDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly botToken: string;
    readonly routeId: string;
    readonly channelId: string;
  } | null> => {
    const plan = discordChatRouteReadPlan(args);
    const [route] = await get(db$)
      .select({
        ...plan.columns,
        typingAccessKey: discordChatThreadRoutes.typingAccessKey,
        typingAccessUntil: discordChatThreadRoutes.typingAccessUntil,
      })
      .from(discordChatThreadRoutes)
      .where(plan.condition)
      .limit(plan.limit);
    signal.throwIfAborted();
    if (!route) {
      recordTypingOutcome({ phase: "refresh", runId: args.runId }, "skipped", {
        reason: "route_unavailable",
      });
      return null;
    }
    const channelId = route.destinationChannelId ?? route.channelId;
    // Before the first reply creates a native thread, the callback target is
    // its future thread ID. Admission already typed in the actual source.
    const limited = await set(
      typingRateLimited$,
      channelId,
      { phase: "refresh", runId: args.runId },
      signal,
    );
    if (limited) {
      return null;
    }
    const current = await set(
      requireDiscordBinding$,
      {
        orgId: args.orgId,
        userId: args.userId,
        guildId: args.target.guildId ?? undefined,
      },
      signal,
    );
    signal.throwIfAborted();
    if (current.kind === "denied") {
      return await set(
        typingAccessDenied$,
        current.response,
        {
          runId: args.runId,
          channelId,
          reason: "binding_unavailable",
        },
        signal,
      );
    }
    if (
      current.binding.connectionId !== args.target.connectionId ||
      current.binding.discordUserId !== args.target.discordUserId
    ) {
      recordTypingOutcome({ phase: "refresh", runId: args.runId }, "skipped", {
        channelId,
        reason: "binding_changed",
      });
      return null;
    }
    const accessKey = [
      current.binding.connectionId,
      current.binding.discordUserId,
      args.target.guildId,
      channelId,
    ].join(":");
    const allowed = {
      botToken: current.botToken,
      routeId: route.id,
      channelId,
    };
    if (
      route.typingAccessKey === accessKey &&
      route.typingAccessUntil !== null &&
      route.typingAccessUntil.getTime() > now()
    ) {
      return allowed;
    }
    const access = await resolveDiscordProviderAccess(
      {
        ...current.binding,
        botToken: current.botToken,
        channelId,
        mode: "write",
      },
      signal,
    );
    signal.throwIfAborted();
    if (access.kind === "denied") {
      return await set(
        typingAccessDenied$,
        access.response,
        {
          runId: args.runId,
          channelId,
          reason: "provider_access_unavailable",
        },
        signal,
      );
    }
    await set(writeDb$)
      .update(discordChatThreadRoutes)
      .set({
        typingAccessKey: accessKey,
        typingAccessUntil: new Date(now() + TYPING_ACCESS_REUSE_MS),
      })
      .where(eq(discordChatThreadRoutes.id, route.id));
    signal.throwIfAborted();
    return allowed;
  },
);

const loadActiveDiscordRun$ = command(
  async (
    { get },
    args: { readonly runId: string; readonly chatThreadId: string },
    signal: AbortSignal,
  ) => {
    const [run] = await get(db$)
      .select({
        orgId: activeAgentRuns.orgId,
        userId: activeAgentRuns.userId,
      })
      .from(activeAgentRuns)
      .where(
        and(
          eq(activeAgentRuns.runId, args.runId),
          eq(activeAgentRuns.chatThreadId, args.chatThreadId),
          eq(activeAgentRuns.triggerSource, "discord"),
          inArray(activeAgentRuns.status, ACTIVE_RUN_STATUSES),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return run;
  },
);

const refreshDiscordRunTyping$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatThreadId: string;
      readonly target: DiscordDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const context = { phase: "refresh", runId: args.runId } as const;
    const run = await set(loadActiveDiscordRun$, args, signal);
    if (!run) {
      recordTypingOutcome(context, "skipped", {
        reason: "inactive_run",
      });
      return;
    }
    const access = await set(
      currentTypingAccess$,
      { ...args, orgId: run.orgId, userId: run.userId },
      signal,
    );
    if (!access) {
      return;
    }
    // Provider checks take time; a reply may have been delivered meanwhile.
    const stillActive = await set(loadActiveDiscordRun$, args, signal);
    if (!stillActive) {
      recordTypingOutcome(context, "skipped", {
        reason: "inactive_run",
      });
      return;
    }
    await set(sendTyping$, access, context, signal);
  },
);

/**
 * Detached typing for a Discord-triggered run that is still active. Every
 * attempt revalidates the route, binding and feature; destination permission
 * reads are reused for typing within {@link TYPING_ACCESS_REUSE_MS}.
 */
export const scheduleDiscordRunTyping$ = command(
  (
    { set },
    args: {
      readonly runId: string;
      readonly chatThreadId: string;
      readonly target: DiscordDeliveryTarget;
    },
  ): void => {
    const backgroundSignal = new AbortController().signal;
    scheduleTyping(
      set(refreshDiscordRunTyping$, args, backgroundSignal),
      { phase: "refresh", runId: args.runId },
      args.target.channelId,
    );
  },
);
