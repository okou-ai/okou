import { randomUUID } from "node:crypto";
import type { ModelSettings } from "@okouai/api-contracts/contracts/model-reasoning-effort";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command, type Command } from "ccstate";
import { getTableColumns, sql, type SQL, type WithSubquery } from "drizzle-orm";
import type { ZodType } from "zod";
import { explicitModelSettings } from "@okouai/core/auto-run-model";
import { parseRawRows } from "../../lib/db-raw-rows";
import { writeDb$ } from "../external/db";
import { loadNewChatThreadDefaults$ } from "./chat-thread-defaults.service";
import {
  resolveDefaultModelFirstPin$,
  type DefaultModelFirstPin,
} from "./model-selection.service";
import {
  chatThreadEventInsertSql,
  chatThreadServiceTierFromCodex,
} from "./chat-thread-event.service";

export interface IntegrationChatThreadCreation {
  readonly orgId: string;
  readonly userId: string;
  readonly currentTime: Date;
  readonly initialModel: DefaultModelFirstPin;
}

/** Ordinary values only; validate a default only after the route is absent. */
export function integrationChatThreadValues(
  args: IntegrationChatThreadCreation,
  id: string,
  defaults: {
    readonly modelSettings: ModelSettings;
  },
) {
  return {
    id,
    userId: args.userId,
    orgId: args.orgId,
    selectedModel: args.initialModel.selectedModel,
    codexServiceTier:
      args.initialModel.serviceTier === "priority" ? ("fast" as const) : null,
    modelSettings: explicitModelSettings(defaults.modelSettings),
    title: null,
    lastReadAt: args.currentTime,
    lastMessageAt: args.currentTime,
    createdAt: args.currentTime,
    updatedAt: args.currentTime,
  };
}

export function integrationThreadCreatedEventSql(
  orgId: string,
  thread: ReturnType<typeof integrationChatThreadValues>,
  source?: Parameters<typeof chatThreadEventInsertSql>[1],
) {
  return chatThreadEventInsertSql(
    {
      kind: "created",
      orgId,
      userId: thread.userId,
      chatThreadId: thread.id,
      title: thread.title,
      selectedModel: thread.selectedModel,
      modelSettings: thread.modelSettings,
      serviceTier: chatThreadServiceTierFromCodex(thread.codexServiceTier),
      createdAt: thread.createdAt,
    },
    source,
  );
}

type IntegrationChatThreadValues = ReturnType<
  typeof integrationChatThreadValues
>;

export function requiredRouteRow<TRow>(
  rows: readonly TRow[],
  message: string,
): TRow {
  const [row] = rows;
  if (!row) {
    throw new Error(message);
  }
  return row;
}

/**
 * `INSERT INTO chat_threads … SELECT … FROM <inserted route CTE>`: the thread
 * row exists only when the same statement's `ON CONFLICT DO NOTHING` route
 * insert won. The route's thread FK is checked at statement end, so a losing
 * creator never writes a speculative thread that must be deleted again.
 */
export function integrationChatThreadInsertFromRouteSql(
  thread: IntegrationChatThreadValues,
  insertedRoute: WithSubquery | SQL,
): SQL {
  const columns = getTableColumns(chatThreads);
  const entries = (
    Object.keys(thread) as (keyof IntegrationChatThreadValues)[]
  ).map((key) => {
    return { column: columns[key], value: thread[key] };
  });
  const names = entries.map(({ column }) => {
    return sql.identifier(column.name);
  });
  // Parameter types are inferred from the INSERT target columns.
  const values = entries.map(({ column, value }) => {
    return sql.param(value, column);
  });
  return sql`INSERT INTO ${chatThreads} (${sql.join(names, sql`, `)})
    SELECT ${sql.join(values, sql`, `)} FROM ${insertedRoute}`;
}

/**
 * Commit a winning route insert, its `chat_threads` row, and its `created`
 * thread event in one statement. The thread's `RETURNING` gates event
 * publication because the base-table snapshot cannot see the new thread row.
 */
export function integrationRouteAndThreadCreationSql(args: {
  readonly orgId: string;
  readonly thread: IntegrationChatThreadValues;
  readonly routeCteName: string;
  readonly threadCteName: string;
  readonly routeInsertSql: SQL;
  readonly resultSql: SQL;
}): SQL {
  const routeCte = sql.identifier(args.routeCteName);
  const threadCte = sql.identifier(args.threadCteName);
  const insertedThread = sql`${integrationChatThreadInsertFromRouteSql(
    args.thread,
    sql`${routeCte}`,
  )} RETURNING ${chatThreads.id}`;
  return integrationThreadCreatedEventSql(args.orgId, args.thread, {
    cte: sql`${routeCte} AS (${args.routeInsertSql}), ${threadCte} AS (${insertedThread})`,
    gate: sql`EXISTS (SELECT 1 FROM ${threadCte})`,
    result: args.resultSql,
  });
}

/**
 * The unique route and its new thread/event commit in this command alone.
 * One `INSERT … ON CONFLICT DO NOTHING` decides a concurrent create; the loser
 * reads the committed winner once. The thread row is inserted by the same
 * statement only when the route insert wins.
 */
export function createEnsureIntegrationChatThreadRoute<
  TArgs extends Omit<IntegrationChatThreadCreation, "initialModel"> & {
    readonly initialModel?: DefaultModelFirstPin;
  },
  TRow,
>(config: {
  readonly routeCteName: string;
  readonly threadCteName: string;
  readonly resultSql: SQL;
  readonly schema: ZodType<TRow>;
  readonly conflictErrorMessage: string;
  readonly readRoute$: Command<Promise<TRow | undefined>, [TArgs, AbortSignal]>;
  readonly routeInsertSql$: Command<SQL, [TArgs, string]>;
  readonly syncRoute$?: Command<Promise<TRow>, [TRow, TArgs, AbortSignal]>;
}): Command<Promise<TRow>, [TArgs, AbortSignal]> {
  return command(async ({ set }, args: TArgs, signal: AbortSignal) => {
    let route = await set(config.readRoute$, args, signal);
    signal.throwIfAborted();
    if (!route) {
      const initialModel =
        args.initialModel ??
        (await set(
          resolveDefaultModelFirstPin$,
          {
            orgId: args.orgId,
            userId: args.userId,
            orgPlanCapabilities: undefined,
          },
          signal,
        ));
      signal.throwIfAborted();
      const defaults = await set(
        loadNewChatThreadDefaults$,
        { orgId: args.orgId, userId: args.userId },
        signal,
      );
      signal.throwIfAborted();
      const thread = integrationChatThreadValues(
        { ...args, initialModel },
        randomUUID(),
        defaults,
      );
      const [inserted] = parseRawRows(
        config.schema,
        await set(writeDb$).execute(
          integrationRouteAndThreadCreationSql({
            orgId: args.orgId,
            thread,
            routeCteName: config.routeCteName,
            threadCteName: config.threadCteName,
            routeInsertSql: set(config.routeInsertSql$, args, thread.id),
            resultSql: config.resultSql,
          }),
        ),
      );
      signal.throwIfAborted();
      if (inserted) {
        return inserted;
      }
      // ON CONFLICT waited for the winner's commit. A new statement sees it;
      // the losing statement's original snapshot cannot resolve that winner.
      const winner = await set(config.readRoute$, args, signal);
      signal.throwIfAborted();
      if (!winner) {
        throw new Error(config.conflictErrorMessage);
      }
      route = winner;
    }
    const resolved = config.syncRoute$
      ? await set(config.syncRoute$, route, args, signal)
      : route;
    signal.throwIfAborted();
    return resolved;
  });
}
