import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { telegramChatThreadRoutes } from "@okouai/db/schema/telegram-chat-thread-route";
import { and, eq, sql } from "drizzle-orm";

import { db$, writeDb$ } from "../external/db";
import { command } from "ccstate";
import { randomUUID } from "node:crypto";
import { object, string, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import { loadNewChatThreadDefaults$ } from "./chat-thread-defaults.service";
import {
  integrationChatThreadValues,
  integrationRouteAndThreadCreationSql,
  integrationThreadCreatedEventSql,
  requiredRouteRow,
  type IntegrationChatThreadCreation,
} from "./integration-chat-thread-publication";
import {
  INTEGRATION_DM_SESSION_KEY,
  isIntegrationDmSessionKey,
} from "../../lib/integration-dm-session";

export interface TelegramOwnerLink {
  readonly kind: "official";
  readonly id: string;
}

interface TelegramChatThreadRouteKey {
  readonly ownerLink: TelegramOwnerLink;
  readonly chatId: string;
  readonly rootMessageId: string;
}

interface TelegramChatThreadBinding {
  readonly chatThreadId: string;
}

type TelegramChatThreadCreateArgs = IntegrationChatThreadCreation;

const ROUTE_COLUMNS = {
  id: telegramChatThreadRoutes.id,
  chatId: telegramChatThreadRoutes.chatId,
  chatThreadId: telegramChatThreadRoutes.chatThreadId,
} as const;

function routeWhere(key: TelegramChatThreadRouteKey) {
  return and(
    eq(telegramChatThreadRoutes.telegramOfficialUserLinkId, key.ownerLink.id),
    key.rootMessageId === INTEGRATION_DM_SESSION_KEY
      ? undefined
      : eq(telegramChatThreadRoutes.chatId, key.chatId),
    eq(telegramChatThreadRoutes.rootMessageId, key.rootMessageId),
  );
}

const syncTelegramRouteDmDestination$ = command(
  async (
    { set },
    args: {
      readonly route: {
        readonly id: string;
        readonly chatId: string;
        readonly chatThreadId: string;
      };
      readonly key: TelegramChatThreadRouteKey;
    },
    signal?: AbortSignal,
  ) => {
    if (
      args.key.rootMessageId !== INTEGRATION_DM_SESSION_KEY ||
      args.route.chatId === args.key.chatId
    ) {
      return args.route;
    }
    const [updated] = await set(writeDb$)
      .update(telegramChatThreadRoutes)
      .set({ chatId: args.key.chatId })
      .where(
        and(
          eq(telegramChatThreadRoutes.id, args.route.id),
          routeWhere(args.key),
        ),
      )
      .returning({ chatId: telegramChatThreadRoutes.chatId });
    signal?.throwIfAborted();
    if (!updated) {
      throw new Error("Failed to update Telegram DM route destination");
    }
    return { ...args.route, ...updated };
  },
);

const findTelegramRouteWithDmSync$ = command(
  async (
    { set },
    key: TelegramChatThreadRouteKey,
  ): Promise<
    | {
        readonly id: string;
        readonly chatId: string;
        readonly chatThreadId: string;
      }
    | undefined
  > => {
    const [existing] = await set(writeDb$)
      .select(ROUTE_COLUMNS)
      .from(telegramChatThreadRoutes)
      .innerJoin(
        chatThreads,
        eq(chatThreads.id, telegramChatThreadRoutes.chatThreadId),
      )
      .where(routeWhere(key))
      .limit(1);
    return existing
      ? await set(syncTelegramRouteDmDestination$, { route: existing, key })
      : undefined;
  },
);

export const persistTelegramReplyChainRoute$ = command(
  async (
    { set },
    args: {
      readonly ownerLink: TelegramOwnerLink;
      readonly chatId: string;
      readonly previousRootMessageId: string | null;
      readonly isDirectMessage: boolean;
      readonly botReplyMessageId: string;
      readonly chatThreadId: string;
      readonly runStatus: "completed" | "failed";
      readonly currentTime: Date;
    },
  ): Promise<void> => {
    const db = set(writeDb$);
    if (
      args.previousRootMessageId === "dm" ||
      (args.previousRootMessageId !== null &&
        isIntegrationDmSessionKey(args.previousRootMessageId))
    ) {
      return;
    }

    if (args.previousRootMessageId === null || args.isDirectMessage) {
      await set(bindTelegramReplyMessageRoute$, {
        ownerLink: args.ownerLink,
        chatId: args.chatId,
        rootMessageId: args.botReplyMessageId,
        chatThreadId: args.chatThreadId,
        currentTime: args.currentTime,
      });
      return;
    }

    if (args.runStatus !== "completed") {
      return;
    }
    const [updated] = await db
      .update(telegramChatThreadRoutes)
      .set({ rootMessageId: args.botReplyMessageId })
      .where(
        and(
          routeWhere({
            ownerLink: args.ownerLink,
            chatId: args.chatId,
            rootMessageId: args.previousRootMessageId,
          }),
          eq(telegramChatThreadRoutes.chatThreadId, args.chatThreadId),
        ),
      )
      .returning({ id: telegramChatThreadRoutes.id });
    if (updated) {
      return;
    }
    const existing = await set(findTelegramRouteWithDmSync$, {
      ownerLink: args.ownerLink,
      chatId: args.chatId,
      rootMessageId: args.botReplyMessageId,
    });
    if (existing?.chatThreadId !== args.chatThreadId) {
      throw new Error("Failed to advance Telegram reply-chain route");
    }
  },
);

export const bindTelegramReplyMessageRoute$ = command(
  async (
    { set },
    args: TelegramChatThreadRouteKey & {
      readonly chatThreadId: string;
      readonly currentTime: Date;
    },
  ): Promise<void> => {
    const [inserted] = await set(writeDb$)
      .insert(telegramChatThreadRoutes)
      .values({
        telegramOfficialUserLinkId: args.ownerLink.id,
        chatId: args.chatId,
        rootMessageId: args.rootMessageId,
        chatThreadId: args.chatThreadId,
        createdAt: args.currentTime,
      })
      .onConflictDoNothing()
      .returning({ id: telegramChatThreadRoutes.id });
    if (inserted) {
      return;
    }
    const existing = await set(findTelegramRouteWithDmSync$, args);
    if (existing?.chatThreadId !== args.chatThreadId) {
      throw new Error(
        "Telegram reply-chain route conflicts with another thread",
      );
    }
  },
);

/**
 * The unique route and its new thread/event commit in this command alone.
 * One `INSERT … ON CONFLICT DO NOTHING` decides a concurrent create; the loser
 * reads the committed winner once. The thread row is inserted by the same
 * statement only when the route insert wins.
 */
export const ensureTelegramChatThreadRoute$ = command(
  async (
    { get, set },
    args: TelegramChatThreadRouteKey & TelegramChatThreadCreateArgs,
    signal: AbortSignal,
  ): Promise<TelegramChatThreadBinding> => {
    const defaults = await set(
      loadNewChatThreadDefaults$,
      { orgId: args.orgId, userId: args.userId },
      signal,
    );
    const db = set(writeDb$);
    const readDb = get(db$);
    let [route] = await readDb
      .select(ROUTE_COLUMNS)
      .from(telegramChatThreadRoutes)
      .innerJoin(
        chatThreads,
        eq(chatThreads.id, telegramChatThreadRoutes.chatThreadId),
      )
      .where(routeWhere(args))
      .limit(1);
    signal.throwIfAborted();
    if (!route) {
      const thread = integrationChatThreadValues(args, randomUUID(), defaults);
      const insert = db
        .insert(telegramChatThreadRoutes)
        .values({
          telegramOfficialUserLinkId: args.ownerLink.id,
          chatId: args.chatId,
          rootMessageId: args.rootMessageId,
          chatThreadId: thread.id,
          createdAt: args.currentTime,
        })
        .onConflictDoNothing()
        .returning(ROUTE_COLUMNS);
      const [inserted] = parseRawRows(
        object({ id: uuid(), chatId: string(), chatThreadId: uuid() }),
        await db.execute(
          integrationRouteAndThreadCreationSql({
            orgId: args.orgId,
            thread,
            routeCteName: "inserted_telegram_route",
            threadCteName: "inserted_telegram_thread",
            routeInsertSql: insert.getSQL(),
            resultSql: sql`SELECT id, chat_id AS "chatId", chat_thread_id AS "chatThreadId"
              FROM inserted_telegram_route`,
          }),
        ),
      );
      signal.throwIfAborted();
      if (inserted) {
        return inserted;
      }
      // ON CONFLICT waited for the winner's commit; read it once in a fresh
      // statement, never through the creation statement's old snapshot.
      route = requiredRouteRow(
        await readDb
          .select(ROUTE_COLUMNS)
          .from(telegramChatThreadRoutes)
          .innerJoin(
            chatThreads,
            eq(chatThreads.id, telegramChatThreadRoutes.chatThreadId),
          )
          .where(routeWhere(args))
          .limit(1),
        "Failed to resolve Telegram chat thread route after conflict",
      );
      signal.throwIfAborted();
    }
    const synced = await set(
      syncTelegramRouteDmDestination$,
      { route, key: args },
      signal,
    );
    signal.throwIfAborted();
    return synced;
  },
);

export const createTelegramChatThread$ = command(
  async (
    { set },
    args: TelegramChatThreadCreateArgs,
    signal: AbortSignal,
  ): Promise<TelegramChatThreadBinding> => {
    const defaults = await set(
      loadNewChatThreadDefaults$,
      { orgId: args.orgId, userId: args.userId },
      signal,
    );
    const thread = integrationChatThreadValues(args, randomUUID(), defaults);
    const db = set(writeDb$);
    const insert = db
      .insert(chatThreads)
      .values(thread)
      .returning({ id: chatThreads.id });
    // Use RETURNING: another CTE cannot read this inserted base row in the
    // statement snapshot. Creation, sequence reservation and publication commit
    // together.
    await db.execute(
      integrationThreadCreatedEventSql(args.orgId, thread, {
        cte: sql`inserted_thread AS (${insert.getSQL()})`,
        gate: sql`EXISTS (SELECT 1 FROM inserted_thread)`,
      }),
    );
    signal.throwIfAborted();
    return { chatThreadId: thread.id };
  },
);
