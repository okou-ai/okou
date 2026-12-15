import {
  agentPhoneRouteLinkColumn,
  agentPhoneGroupRouteKey,
  agentPhoneGroupMessageRouteKey,
  agentPhoneGroupReplyRouteKey,
  type AgentPhoneChannel,
} from "./agentphone-shared.service";
import { agentphoneChatThreadRoutes } from "@okouai/db/schema/agentphone-chat-thread-route";
import { chatAgentphoneContext } from "@okouai/db/schema/chat-agentphone-context";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { and, eq, inArray, sql } from "drizzle-orm";
import { object, string, uuid } from "zod";

import { db$, writeDb$ } from "../external/db";
import { command } from "ccstate";
import {
  createEnsureIntegrationChatThreadRoute,
  type IntegrationChatThreadCreation,
} from "./integration-chat-thread-publication";

interface AgentPhoneChatThreadRouteKey {
  readonly agentphoneUserLinkId: string;
  readonly channel?: AgentPhoneChannel;
  readonly rootMessageId: string;
}

interface AgentPhoneChatThreadCreateArgs extends IntegrationChatThreadCreation {
  readonly conversationId: string | null;
}

export const resolveAgentPhoneGroupChatRoot$ = command(
  async (
    { get },
    args: {
      readonly userLinkId: string;
      readonly conversationId: string;
      readonly replyToMessageId: string | null;
    },
    signal: AbortSignal,
  ): Promise<string> => {
    const replyToMessageId = args.replyToMessageId;
    const groupRoot = agentPhoneGroupRouteKey(args.conversationId);
    if (!replyToMessageId) {
      return groupRoot;
    }
    // Input contexts retain the route used by every prompt, including replies
    // to replies and messages accepted before per-message group routing.
    const [parent] = await get(db$)
      .select({ rootMessageId: agentphoneChatThreadRoutes.rootMessageId })
      .from(agentphoneChatThreadRoutes)
      .innerJoin(
        chatAgentphoneContext,
        and(
          eq(
            chatAgentphoneContext.chatThreadId,
            agentphoneChatThreadRoutes.chatThreadId,
          ),
          eq(
            chatAgentphoneContext.rootMessageId,
            agentphoneChatThreadRoutes.rootMessageId,
          ),
        ),
      )
      .where(
        and(
          eq(agentphoneChatThreadRoutes.agentphoneUserLinkId, args.userLinkId),
          eq(agentphoneChatThreadRoutes.conversationId, args.conversationId),
          eq(chatAgentphoneContext.userLinkId, args.userLinkId),
          eq(chatAgentphoneContext.conversationId, args.conversationId),
          eq(chatAgentphoneContext.messageId, replyToMessageId),
          eq(chatAgentphoneContext.channel, "imessage"),
          eq(chatAgentphoneContext.isGroup, true),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    // Only replies already inside a branch reuse it. Replies to the main
    // conversation or an ambient message fork at the quoted provider message.
    if (parent && parent.rootMessageId !== groupRoot) {
      return parent.rootMessageId;
    }
    if (!parent) {
      const sentReplyRoot = agentPhoneGroupMessageRouteKey(
        args.conversationId,
        replyToMessageId,
      );
      const routes = await get(db$)
        .select({
          rootMessageId: agentphoneChatThreadRoutes.rootMessageId,
          chatThreadId: agentphoneChatThreadRoutes.chatThreadId,
        })
        .from(agentphoneChatThreadRoutes)
        .where(
          and(
            eq(
              agentphoneChatThreadRoutes.agentphoneUserLinkId,
              args.userLinkId,
            ),
            eq(agentphoneChatThreadRoutes.conversationId, args.conversationId),
            inArray(agentphoneChatThreadRoutes.rootMessageId, [
              groupRoot,
              sentReplyRoot,
            ]),
          ),
        );
      signal.throwIfAborted();
      const main = routes.find((route) => {
        return route.rootMessageId === groupRoot;
      });
      const sent = routes.find((route) => {
        return route.rootMessageId === sentReplyRoot;
      });
      // Keep sent branch answers and historical routes usable. An older API
      // callback may have aliased a main-thread answer during request drain;
      // its reply must still fork instead of following that alias to the main.
      if (sent && sent.chatThreadId !== main?.chatThreadId) {
        return sent.rootMessageId;
      }
    }
    return agentPhoneGroupReplyRouteKey(args.conversationId, replyToMessageId);
  },
);

function routeWhere(key: AgentPhoneChatThreadRouteKey) {
  return and(
    eq(agentPhoneRouteLinkColumn(key.channel), key.agentphoneUserLinkId),
    eq(agentphoneChatThreadRoutes.rootMessageId, key.rootMessageId),
  );
}

const ROUTE_COLUMNS = {
  id: agentphoneChatThreadRoutes.id,
  conversationId: agentphoneChatThreadRoutes.conversationId,
  chatThreadId: agentphoneChatThreadRoutes.chatThreadId,
} as const;

const routeRowSchema = object({
  id: uuid(),
  conversationId: string().nullable(),
  chatThreadId: uuid(),
});

type AgentPhoneRouteArgs = AgentPhoneChatThreadRouteKey &
  AgentPhoneChatThreadCreateArgs;

const readAgentPhoneRoute$ = command(
  async ({ set }, args: AgentPhoneRouteArgs, signal: AbortSignal) => {
    const [route] = await set(writeDb$)
      .select(ROUTE_COLUMNS)
      .from(agentphoneChatThreadRoutes)
      .innerJoin(
        chatThreads,
        eq(chatThreads.id, agentphoneChatThreadRoutes.chatThreadId),
      )
      .where(routeWhere(args))
      .limit(1);
    signal.throwIfAborted();
    return route;
  },
);

const insertAgentPhoneRouteSql$ = command(
  ({ set }, args: AgentPhoneRouteArgs, chatThreadId: string) => {
    return set(writeDb$)
      .insert(agentphoneChatThreadRoutes)
      .values({
        agentphoneUserLinkId:
          args.channel === "whatsapp" ? null : args.agentphoneUserLinkId,
        whatsappUserLinkId:
          args.channel === "whatsapp" ? args.agentphoneUserLinkId : null,
        rootMessageId: args.rootMessageId,
        conversationId: args.conversationId,
        chatThreadId,
        createdAt: args.currentTime,
      })
      .onConflictDoNothing({
        target: [
          agentPhoneRouteLinkColumn(args.channel),
          agentphoneChatThreadRoutes.rootMessageId,
        ],
      })
      .returning(ROUTE_COLUMNS)
      .getSQL();
  },
);

const syncAgentPhoneRouteConversation$ = command(
  async (
    { set },
    route: {
      readonly id: string;
      readonly conversationId: string | null;
      readonly chatThreadId: string;
    },
    args: AgentPhoneRouteArgs,
    signal: AbortSignal,
  ) => {
    if (route.conversationId !== args.conversationId) {
      await set(writeDb$)
        .update(agentphoneChatThreadRoutes)
        .set({ conversationId: args.conversationId })
        .where(eq(agentphoneChatThreadRoutes.id, route.id));
    }
    signal.throwIfAborted();
    return route;
  },
);

export const ensureAgentPhoneChatThreadRoute$ =
  createEnsureIntegrationChatThreadRoute<
    AgentPhoneRouteArgs,
    {
      readonly id: string;
      readonly conversationId: string | null;
      readonly chatThreadId: string;
    }
  >({
    routeCteName: "inserted_agentphone_route",
    threadCteName: "inserted_agentphone_thread",
    resultSql: sql`SELECT id, conversation_id AS "conversationId",
      chat_thread_id AS "chatThreadId" FROM inserted_agentphone_route
      WHERE EXISTS (SELECT 1 FROM inserted)`,
    schema: routeRowSchema,
    conflictErrorMessage:
      "Failed to resolve AgentPhone chat thread route after conflict",
    readRoute$: readAgentPhoneRoute$,
    routeInsertSql$: insertAgentPhoneRouteSql$,
    syncRoute$: syncAgentPhoneRouteConversation$,
  });
