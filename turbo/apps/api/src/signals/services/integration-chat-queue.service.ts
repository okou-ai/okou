import { writeDb$ } from "../external/db";
import { chatEmailContext } from "@okouai/db/schema/email-integration";
import { chatAgentphoneContext } from "@okouai/db/schema/chat-agentphone-context";
import { chatDiscordContext } from "@okouai/db/schema/chat-discord-context";
import { chatFeishuContext } from "@okouai/db/schema/chat-feishu-context";
import { chatSlackContext } from "@okouai/db/schema/chat-slack-context";
import { chatTeamsContext } from "@okouai/db/schema/chat-teams-context";
import { chatTelegramContext } from "@okouai/db/schema/chat-telegram-context";
import { discordChatIngress } from "@okouai/db/schema/discord-chat-ingress";
import { feishuChatIngress } from "@okouai/db/schema/feishu-chat-ingress";
import { slackChatIngress } from "@okouai/db/schema/slack-chat-ingress";
import { command, type Command } from "ccstate";
import { randomUUID } from "node:crypto";
import {
  eq,
  and,
  exists,
  getTableColumns,
  lt,
  lte,
  or,
  sql,
  type InferInsertModel,
  type SQL,
} from "drizzle-orm";
import {
  QueryBuilder,
  type AnyPgColumn,
  type PgTable,
} from "drizzle-orm/pg-core";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  chatThreadEvents,
  chatThreadEventSequences,
} from "@okouai/db/schema/chat-thread-event";
import { parseRawRows } from "../../lib/db-raw-rows";
import { nowDate } from "../../lib/time";
import { waitUntil } from "../context/wait-until";
import {
  publishThreadListChanged,
  publishThreadListChangedSafely,
} from "../external/realtime";
import { settle } from "../utils";
import {
  projectCommittedChatThreadSearch$,
  publishChatThreadMessageCreated$,
} from "./chat-event-publication.service";
import { chatQueueWaitNotice$ } from "./chat-queue-wait-notice";
import {
  enqueuedChatQueueWaitReason$,
  notifyRunningChatRunOfPendingInput$,
  pickEnqueuedChatThread$,
} from "./chat-thread-queue-drain.service";
import { touchNativeChatThread$ } from "./native-chat-event-write.service";
import { prepareChatEvent } from "./chat-event.service";
import {
  resolveEnqueuedChatInputModel$,
  type ThreadModelReplacement,
} from "./chat-input-model.service";
import {
  canonicalChatEventAppendCtes,
  chatEventAppendResultSchema,
} from "./chat-event-append.service";
import { queuedChatThreads } from "@okouai/db/schema/queued-chat-thread";
import { queuedChatThreadEnqueuePlan } from "./queued-chat-thread.service";
import { chatThreadServiceTierFromCodex } from "./chat-thread-event.service";

type IntegrationIngressReceipt =
  | {
      readonly kind: "discord";
      readonly ingressId: string;
      readonly routeId: string;
      readonly claimToken: string;
    }
  | { readonly kind: "slack" | "feishu"; readonly ingressId: string };

type IntegrationContext = Exclude<
  NonNullable<ReturnType<typeof prepareChatEvent>["displayContext"]>,
  { readonly type: "agent_run" | "automation" }
>;

/** The provider context row the integration input references. */
function integrationContextSql(
  context: IntegrationContext,
  chatThreadId: string,
  createdAt: Date,
): SQL {
  if (context.type === "email") {
    return gatedIntegrationContextSql(chatEmailContext, {
      ...context,
      createdAt,
    });
  }
  if (context.type === "wechat") {
    throw new Error("WeChat inputs use their atomic statement writer");
  }
  if (context.type === "discord") {
    return gatedIntegrationContextSql(
      chatDiscordContext,
      {
        ...context.snapshot,
        id: context.id,
        chatThreadId,
        createdAt,
      },
      sql`(id)`,
    );
  } else if (context.type === "slack") {
    return gatedIntegrationContextSql(chatSlackContext, {
      ...context,
      createdAt,
    });
  } else if (context.type === "feishu") {
    return gatedIntegrationContextSql(chatFeishuContext, {
      ...context,
      createdAt,
    });
  } else if (context.type === "teams") {
    return gatedIntegrationContextSql(chatTeamsContext, {
      ...context,
      createdAt,
    });
  } else if (context.type === "telegram") {
    return gatedIntegrationContextSql(chatTelegramContext, {
      ...context,
      createdAt,
    });
  }
  return gatedIntegrationContextSql(chatAgentphoneContext, {
    ...context,
    createdAt,
  });
}

function discordIntegrationClaimPlan(
  ingress: Extract<IntegrationIngressReceipt, { readonly kind: "discord" }>,
  currentTime: Date,
) {
  return {
    values: {
      status: "processed" as const,
      claimToken: null,
      claimedAt: null,
      retryAt: null,
      lastErrorClass: null,
      lastError: null,
      updatedAt: currentTime,
    },
    condition: and(
      eq(discordChatIngress.id, ingress.ingressId),
      eq(discordChatIngress.status, "processing"),
      eq(discordChatIngress.claimToken, ingress.claimToken),
      eq(discordChatIngress.routeId, ingress.routeId),
    ),
  };
}

/** Keep partial INSERT targets and each schema encoder; omitted values retain
 * their database defaults. Drizzle's INSERT SELECT requires every column. */
function gatedIntegrationContextSql<T extends PgTable>(
  table: T,
  values: InferInsertModel<T>,
  conflictTarget: SQL = sql.empty(),
): SQL {
  const columns = getTableColumns(table);
  const entries = Object.entries(values).flatMap(([key, value]) => {
    const column = columns[key];
    return column !== undefined && value !== undefined
      ? [{ column, value }]
      : [];
  });
  const names = entries.map(({ column }) => {
    return sql.identifier(column.name);
  });
  const parameters = entries.map(({ column, value }) => {
    return sql.param(value, column);
  });
  return sql`INSERT INTO ${table} (${sql.join(names, sql`, `)})
    SELECT ${sql.join(parameters, sql`, `)} FROM claimed_ingress
    ON CONFLICT ${conflictTarget} DO NOTHING RETURNING id`;
}

/** One reservation owns both model and optional tier events, in that order. */
export function integrationModelReplacementSql(
  replacement: ThreadModelReplacement | null,
  updatedAt: Date,
  extraCondition?: SQL,
): SQL {
  if (!replacement) {
    return sql`model_events AS (SELECT id FROM inserted WHERE false)`;
  }
  const tierChanged =
    replacement.codexServiceTier !== replacement.replacedCodexServiceTier;
  const count = tierChanged ? 2 : 1;
  const modelId = randomUUID();
  const tierId = randomUUID();
  const tier = chatThreadServiceTierFromCodex(replacement.codexServiceTier);
  const tierSet = tierChanged
    ? sql`, codex_service_tier = ${sql.param(replacement.codexServiceTier, chatThreads.codexServiceTier)}`
    : sql.empty();
  const changed = sql`UPDATE ${chatThreads}
    SET selected_model = ${sql.param(replacement.selectedModel, chatThreads.selectedModel)}${tierSet},
      updated_at = ${sql.param(updatedAt, chatThreads.updatedAt)}
    WHERE ${and(
      eq(chatThreads.id, replacement.chatThreadId),
      eq(chatThreads.userId, replacement.userId),
      eq(chatThreads.selectedModel, replacement.replacedModel),
      exists(new QueryBuilder().select().from(sql`inserted`)),
      extraCondition,
    )}
    RETURNING id`;
  return sql`model_changed AS (${changed}),
    model_reserved AS (
      INSERT INTO ${chatThreadEventSequences} (user_id, org_id, last_seq_id)
      SELECT ${replacement.userId}, ${replacement.orgId}, ${count} FROM model_changed
      ON CONFLICT (user_id, org_id) DO UPDATE
        SET last_seq_id = ${chatThreadEventSequences.lastSeqId} + ${count}
      RETURNING last_seq_id
    ), model_events AS (
      INSERT INTO ${chatThreadEvents}
        (id, user_id, org_id, seq_id, chat_thread_id, kind,
         selected_model, service_tier, created_at)
      SELECT CASE WHEN event.ordinal = 0 THEN ${modelId}::uuid ELSE ${tierId}::uuid END,
        ${replacement.userId}, ${replacement.orgId},
        model_reserved.last_seq_id - ${count} + 1 + event.ordinal,
        ${replacement.chatThreadId}::uuid,
        CASE WHEN event.ordinal = 0 THEN 'model_selection_updated'::chat_thread_event_kind
          ELSE 'service_tier_updated'::chat_thread_event_kind END,
        CASE WHEN event.ordinal = 0 THEN ${replacement.selectedModel} ELSE NULL END,
        CASE WHEN event.ordinal = 1 THEN ${tier} ELSE NULL END,
        ${sql.param(updatedAt, chatThreadEvents.createdAt)}
      FROM model_reserved CROSS JOIN (VALUES (0), (1)) AS event(ordinal)
      WHERE event.ordinal < ${count}
      ON CONFLICT (id) DO NOTHING RETURNING id
    )`;
}

/**
 * One integration input, its context, its thread's model replacement and the
 * existing ingress receipt commit together.
 */
export const enqueueIntegrationChatInput$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly input: Parameters<typeof prepareChatEvent>[0];
      readonly threadModelReplacement: ThreadModelReplacement | null;
      readonly ingress?: IntegrationIngressReceipt;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const db = set(writeDb$);
    const prepared = prepareChatEvent(args.input);
    const context = prepared.displayContext;
    if (
      !context ||
      context.type === "agent_run" ||
      context.type === "automation"
    ) {
      throw new Error("Integration input requires its provider context");
    }
    const { createdAt, chatThreadId } = prepared.row;
    const currentTime = nowDate();
    signal.throwIfAborted();
    let claim = sql`SELECT 1 AS id`;
    if (args.ingress?.kind === "discord") {
      const plan = discordIntegrationClaimPlan(args.ingress, currentTime);
      claim = db
        .update(discordChatIngress)
        .set(plan.values)
        .where(plan.condition)
        .returning({ id: discordChatIngress.id })
        .getSQL();
    } else if (args.ingress?.kind === "slack") {
      claim = db
        .update(slackChatIngress)
        .set({
          status: "processed",
          retryAt: null,
          lastErrorClass: null,
          lastError: null,
          updatedAt: currentTime,
        })
        .where(
          and(
            eq(slackChatIngress.id, args.ingress.ingressId),
            eq(slackChatIngress.status, "processing"),
          ),
        )
        .returning({ id: slackChatIngress.id })
        .getSQL();
    }
    const contextWrite = integrationContextSql(
      context,
      chatThreadId,
      createdAt,
    );
    const receipt =
      args.ingress?.kind === "feishu"
        ? db
            .update(feishuChatIngress)
            .set({
              status: "processed",
              lastError: null,
              updatedAt: currentTime,
            })
            .where(
              and(
                eq(feishuChatIngress.id, args.ingress.ingressId),
                eq(feishuChatIngress.status, "processing"),
                sql`(SELECT count(*) FROM inserted) >= 0`,
              ),
            )
            .returning({ id: feishuChatIngress.id })
            .getSQL()
        : sql`SELECT id FROM inserted WHERE false`;
    const queue = queuedChatThreadEnqueuePlan({
      chatThreadId,
      orgId: args.orgId,
    });
    // Dependencies preserve ingress -> context -> event -> model -> queue.
    // A conflicting context still permits the canonical event attempt; only its
    // returned identity may replace the model or advance the queue's timestamp.
    const [event] = parseRawRows(
      chatEventAppendResultSchema,
      await db.execute(sql`
      WITH claimed_ingress AS (${claim}),
      integration_context AS (${contextWrite}),
      ${canonicalChatEventAppendCtes(
        [prepared.row],
        "id",
        sql`
        EXISTS (SELECT 1 FROM claimed_ingress)
        AND (SELECT count(*) FROM integration_context) >= 0`,
      )},
      settled_feishu AS (${receipt}),
      ${integrationModelReplacementSql(
        args.threadModelReplacement,
        currentTime,
        sql`(SELECT count(*) FROM settled_feishu) >= 0`,
      )},
      queued AS (
        INSERT INTO ${queuedChatThreads} (chat_thread_id, org_id, queued_at)
        SELECT ${chatThreadId}::uuid, ${args.orgId},
          ${sql.param(queue.values.queuedAt, queuedChatThreads.queuedAt)} FROM inserted
        WHERE (SELECT count(*) FROM settled_feishu) >= 0
          AND (SELECT count(*) FROM model_events) >= 0
        ON CONFLICT (chat_thread_id) DO UPDATE
          SET queued_at = ${queue.conflict.set.queuedAt}
      )
      SELECT id, created_at::text AS "createdAt", seq_id AS "seqId",
        run_event_sequence_number AS "sequenceNumber" FROM inserted
    `),
    );
    signal.throwIfAborted();
    return event?.id ?? null;
  },
);

export const CANONICAL_INGRESS_STALE_AFTER_MS = 5 * 60 * 1000;
export const CANONICAL_INGRESS_MAX_ATTEMPTS = 5;
export const CANONICAL_INGRESS_SWEEP_LIMIT = 20;

const RETRYABLE_INGRESS_SYSTEM_ERROR_CODES = Object.freeze([
  "40001",
  "40P01",
  "53300",
  "57P01",
  "57P03",
  "EAI_AGAIN",
  "ECONNREFUSED",
  "ECONNRESET",
  "EPIPE",
  "ETIMEDOUT",
  "UND_ERR_CONNECT_TIMEOUT",
]);

export function isRetryableIngressSystemErrorCode(code: string): boolean {
  return (
    code.startsWith("08") || RETRYABLE_INGRESS_SYSTEM_ERROR_CODES.includes(code)
  );
}

export function claimableRetryableIngressCondition(
  columns: {
    readonly status: AnyPgColumn;
    readonly processingAttemptCount: AnyPgColumn;
    readonly retryAt: AnyPgColumn;
    readonly staleTimestamp: AnyPgColumn;
  },
  currentTime: Date,
) {
  const staleBefore = new Date(
    currentTime.getTime() - CANONICAL_INGRESS_STALE_AFTER_MS,
  );
  return or(
    and(
      eq(columns.status, "pending"),
      lt(columns.processingAttemptCount, CANONICAL_INGRESS_MAX_ATTEMPTS),
    ),
    and(
      eq(columns.status, "retryable"),
      lte(columns.retryAt, currentTime),
      lt(columns.processingAttemptCount, CANONICAL_INGRESS_MAX_ATTEMPTS),
    ),
    and(
      eq(columns.status, "processing"),
      lt(columns.staleTimestamp, staleBefore),
      lt(columns.processingAttemptCount, CANONICAL_INGRESS_MAX_ATTEMPTS),
    ),
  );
}

export async function drainCanonicalIngressRows(
  rows: readonly { readonly id: string }[],
  processOne: (ingressId: string) => Promise<boolean>,
  signal: AbortSignal,
): Promise<number> {
  let processed = 0;
  for (const row of rows) {
    const result = await settle(processOne(row.id), signal);
    signal.throwIfAborted();
    if (result.ok && result.value) {
      processed++;
    }
  }
  return processed;
}

export const resolveAndEnqueueIntegrationChatInput$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly input: Extract<
        Parameters<typeof prepareChatEvent>[0],
        { readonly eventType: "input.prompt" }
      >;
      readonly ingress?: IntegrationIngressReceipt;
    },
    signal: AbortSignal,
  ): Promise<string | null> => {
    const enqueuedModel = await set(
      resolveEnqueuedChatInputModel$,
      {
        threadId: args.input.chatThreadId,
        orgId: args.orgId,
        userId: args.userId,
      },
      signal,
    );
    return await set(
      enqueueIntegrationChatInput$,
      {
        orgId: args.orgId,
        input: {
          ...args.input,
          modelSelection: enqueuedModel.modelSelection,
        },
        threadModelReplacement: enqueuedModel.threadModelReplacement,
        ingress: args.ingress,
      },
      signal,
    );
  },
);

export interface ChannelChatThreadCommit {
  readonly orgId: string;
  readonly userId: string;
  readonly chatThreadId: string;
  readonly createdAt: Date;
  readonly eventId: string;
  readonly authorizedScope?: {
    readonly userId: string;
    readonly orgId: string;
  };
  readonly propagateThreadListError?: boolean;
}

export const publishCommittedChannelChatThread$ = command(
  async (
    { set },
    args: ChannelChatThreadCommit,
    signal: AbortSignal,
  ): Promise<void> => {
    await set(
      touchNativeChatThread$,
      {
        chatThreadId: args.chatThreadId,
        createdAt: args.createdAt,
        eventId: args.eventId,
        ...(args.authorizedScope
          ? { authorizedScope: args.authorizedScope }
          : {}),
      },
      signal,
    );
    const owner = { userId: args.userId, orgId: args.orgId };
    if (args.propagateThreadListError) {
      await publishThreadListChanged(owner);
    } else {
      await publishThreadListChangedSafely(owner);
    }
    signal.throwIfAborted();
    waitUntil(
      set(
        projectCommittedChatThreadSearch$,
        { ...owner, threadId: args.chatThreadId },
        signal,
      ),
    );
    await set(
      publishChatThreadMessageCreated$,
      { ...owner, threadId: args.chatThreadId },
      signal,
    );
    signal.throwIfAborted();
  },
);

export function createEnqueuedChannelChatScheduler<TWaitPayload>(
  onWaitNotice$: Command<
    Promise<void>,
    [payload: TWaitPayload, notice: string | null, signal: AbortSignal]
  >,
): Command<
  void,
  [
    args: ChannelChatThreadCommit & { readonly waitPayload: TWaitPayload },
    signal: AbortSignal,
  ]
> {
  const runFollowUp$ = command(
    async (
      { set },
      args: ChannelChatThreadCommit & { readonly waitPayload: TWaitPayload },
      signal: AbortSignal,
    ): Promise<void> => {
      const picked = await settle(
        set(
          pickEnqueuedChatThread$,
          { orgId: args.orgId, chatThreadId: args.chatThreadId },
          signal,
        ),
      );
      signal.throwIfAborted();
      await set(publishCommittedChannelChatThread$, args, signal);
      const noticed = await settle(
        (async () => {
          const pick = await set(
            enqueuedChatQueueWaitReason$,
            {
              orgId: args.orgId,
              chatThreadId: args.chatThreadId,
              eventId: args.eventId,
            },
            signal,
          );
          const notice = await set(
            chatQueueWaitNotice$,
            pick.reason,
            pick.orgId,
            args.userId,
            signal,
          );
          await set(onWaitNotice$, args.waitPayload, notice, signal);
        })(),
      );
      signal.throwIfAborted();
      if (!picked.ok && !noticed.ok) {
        throw new AggregateError(
          [picked.error, noticed.error],
          "Enqueued chat thread pick and wait notice failed",
        );
      }
      if (!picked.ok) {
        throw picked.error;
      }
      if (!noticed.ok) {
        throw noticed.error;
      }
    },
  );

  return command(
    (
      { set },
      args: ChannelChatThreadCommit & { readonly waitPayload: TWaitPayload },
      signal: AbortSignal,
    ): void => {
      waitUntil(set(runFollowUp$, args, signal));
      waitUntil(
        set(notifyRunningChatRunOfPendingInput$, args.chatThreadId, signal),
      );
    },
  );
}
