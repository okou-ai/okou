import { INTEGRATION_DM_SESSION_KEY } from "../../lib/integration-dm-session";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { teamsChatThreadRoutes } from "@okouai/db/schema/teams-chat-thread-route";
import { and, eq, sql } from "drizzle-orm";
import { object, string, uuid } from "zod";

import { writeDb$ } from "../external/db";
import { command } from "ccstate";
import {
  createEnsureIntegrationChatThreadRoute,
  requiredRouteRow,
  type IntegrationChatThreadCreation,
} from "./integration-chat-thread-publication";

interface TeamsChatThreadRouteKey {
  readonly connectionId: string;
  readonly conversationId: string;
  readonly threadId: string;
  readonly userId: string;
}

interface TeamsChatThreadRouteBinding extends TeamsChatThreadRouteKey {
  readonly id: string;
  readonly chatThreadId: string;
}

function routeWhere(key: TeamsChatThreadRouteKey) {
  return and(
    eq(teamsChatThreadRoutes.connectionId, key.connectionId),
    key.threadId === INTEGRATION_DM_SESSION_KEY
      ? undefined
      : eq(teamsChatThreadRoutes.conversationId, key.conversationId),
    eq(teamsChatThreadRoutes.threadId, key.threadId),
    eq(teamsChatThreadRoutes.userId, key.userId),
  );
}

const ROUTE_COLUMNS = {
  id: teamsChatThreadRoutes.id,
  connectionId: teamsChatThreadRoutes.connectionId,
  conversationId: teamsChatThreadRoutes.conversationId,
  threadId: teamsChatThreadRoutes.threadId,
  userId: teamsChatThreadRoutes.userId,
  chatThreadId: teamsChatThreadRoutes.chatThreadId,
} as const;

const createdRouteSchema = object({
  id: uuid(),
  connectionId: uuid(),
  conversationId: string(),
  threadId: string(),
  userId: string(),
  chatThreadId: uuid(),
});

type TeamsRouteArgs = TeamsChatThreadRouteKey & IntegrationChatThreadCreation;

const readTeamsRoute$ = command(
  async ({ set }, args: TeamsRouteArgs, signal: AbortSignal) => {
    const [route] = await set(writeDb$)
      .select(ROUTE_COLUMNS)
      .from(teamsChatThreadRoutes)
      .innerJoin(
        chatThreads,
        eq(chatThreads.id, teamsChatThreadRoutes.chatThreadId),
      )
      .where(routeWhere(args))
      .limit(1);
    signal.throwIfAborted();
    return route;
  },
);

const insertTeamsRouteSql$ = command(
  ({ set }, args: TeamsRouteArgs, chatThreadId: string) => {
    return set(writeDb$)
      .insert(teamsChatThreadRoutes)
      .values({
        connectionId: args.connectionId,
        conversationId: args.conversationId,
        threadId: args.threadId,
        userId: args.userId,
        chatThreadId,
        createdAt: args.currentTime,
      })
      .onConflictDoNothing({
        target: [
          teamsChatThreadRoutes.connectionId,
          teamsChatThreadRoutes.conversationId,
          teamsChatThreadRoutes.threadId,
          teamsChatThreadRoutes.userId,
        ],
      })
      .returning(ROUTE_COLUMNS)
      .getSQL();
  },
);

const syncTeamsDmDestination$ = command(
  async (
    { set },
    route: TeamsChatThreadRouteBinding,
    args: TeamsRouteArgs,
    signal: AbortSignal,
  ): Promise<TeamsChatThreadRouteBinding> => {
    if (
      args.threadId !== INTEGRATION_DM_SESSION_KEY ||
      route.conversationId === args.conversationId
    ) {
      return route;
    }
    const updated = requiredRouteRow(
      await set(writeDb$)
        .update(teamsChatThreadRoutes)
        .set({ conversationId: args.conversationId })
        .where(and(eq(teamsChatThreadRoutes.id, route.id), routeWhere(args)))
        .returning({ conversationId: teamsChatThreadRoutes.conversationId }),
      "Failed to update Teams DM route destination",
    );
    signal.throwIfAborted();
    return { ...route, ...updated };
  },
);

export const ensureTeamsChatThreadRoute$ =
  createEnsureIntegrationChatThreadRoute<
    TeamsRouteArgs,
    TeamsChatThreadRouteBinding
  >({
    routeCteName: "inserted_teams_route",
    threadCteName: "inserted_teams_thread",
    resultSql: sql`SELECT id, connection_id AS "connectionId",
      conversation_id AS "conversationId", thread_id AS "threadId",
      user_id AS "userId", chat_thread_id AS "chatThreadId"
      FROM inserted_teams_route`,
    schema: createdRouteSchema,
    conflictErrorMessage:
      "Failed to resolve Teams chat thread route after conflict",
    readRoute$: readTeamsRoute$,
    routeInsertSql$: insertTeamsRouteSql$,
    syncRoute$: syncTeamsDmDestination$,
  });
