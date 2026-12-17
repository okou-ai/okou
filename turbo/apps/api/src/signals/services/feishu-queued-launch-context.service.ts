import { feishuAccountOwnerCondition } from "./feishu-account-owner";
import type { FeishuPlatform } from "@okouai/core/feishu-platform";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatFeishuContext } from "@okouai/db/schema/chat-feishu-context";
import { feishuChatThreadRoutes } from "@okouai/db/schema/feishu-chat-thread-route";
import { feishuOrgConnections } from "@okouai/db/schema/feishu-org-connection";
import { feishuOrgInstallations } from "@okouai/db/schema/feishu-org-installation";
import { and, eq, isNotNull, ne, or, sql } from "drizzle-orm";
import { computed, type Computed } from "ccstate";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { array, boolean, object, record, string } from "zod";
import { zodDriverValueDecoder } from "../../lib/db-structured-result";

import { db$ } from "../external/db";
import {
  feishuInstallationAvailabilityReadPlan,
  isFeishuInstallationFeatureEnabled,
} from "./feishu-config";

import type { FeishuDeliveryTarget } from "./feishu-chat-callback-payload";
import { buildFeishuSystemPrompt } from "./feishu-dispatch.service";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  chatEventContextJoinCondition,
  chatEventLaunchWhere,
  type IntegrationLaunchSource,
  requireNonNullFields,
} from "./channel-chat-delivery.service";
import { resolveIntegrationNotePrompt } from "./integration-note-prompt.service";
import { contextJsonProjection, contextJsonRows } from "./context-rowset";
import {
  featureSwitchContextFromRows,
  ORG_SENTINEL_USER_ID,
} from "./feature-switch-scope";

const REQUIRED_FEISHU_LAUNCH_FIELDS = [
  "conversationHistory",
  "messageText",
  "messageFiles",
  "chatType",
  "tenantKey",
  "chatId",
  "messageId",
  "threadId",
  "replyInThread",
  "senderOpenId",
  "connectionId",
  "connectorSourceId",
  "installationId",
] as const;

type FeishuLaunchContextRow = Pick<
  typeof chatFeishuContext.$inferSelect,
  | "conversationHistory"
  | "messageText"
  | "messageFiles"
  | "chatType"
  | "chatId"
  | "messageId"
  | "threadId"
  | "replyInThread"
  | "reactionId"
  | "senderOpenId"
  | "connectionId"
  | "installationId"
> & {
  readonly tenantKey: string | null;
  readonly platform: FeishuPlatform;
  readonly routeThreadId: string;
  readonly feishuDisplayName: string | null;
  readonly connectorSourceId: string | null;
};

function requiredFeishuLaunchContext(row: FeishuLaunchContextRow | undefined) {
  return requireNonNullFields(row, REQUIRED_FEISHU_LAUNCH_FIELDS);
}

type FeishuLaunchInput =
  IntegrationLaunchSource | Computed<Promise<IntegrationLaunchSource | null>>;

export type FeishuThreadContext = ReturnType<
  typeof requiredFeishuLaunchContext
>;

const installerOverridesDecoder = zodDriverValueDecoder(
  array(object({ userId: string(), switches: record(string(), boolean()) })),
);

function feishuInstallerOverrideRows(
  args: { readonly orgId: string; readonly userId: string },
  excludeActor: boolean,
) {
  const ownerId = feishuOrgInstallations.ownerUserId;
  return contextJsonRows(
    new QueryBuilder()
      .select({
        payload: contextJsonProjection({
          userId: userFeatureSwitches.userId,
          switches: userFeatureSwitches.switches,
        }).as("payload"),
      })
      .from(userFeatureSwitches)
      .where(
        and(
          eq(userFeatureSwitches.orgId, feishuOrgInstallations.orgId),
          isNotNull(ownerId),
          or(
            eq(feishuOrgInstallations.platform, "lark"),
            eq(feishuOrgInstallations.installationType, "official"),
          ),
          or(
            ne(feishuOrgInstallations.installationType, "official"),
            isNotNull(feishuOrgInstallations.setupCompletedAt),
          ),
          excludeActor
            ? or(
                ne(ownerId, args.userId),
                ne(feishuOrgInstallations.orgId, args.orgId),
              )
            : undefined,
          or(
            eq(userFeatureSwitches.userId, ownerId),
            eq(userFeatureSwitches.userId, ORG_SENTINEL_USER_ID),
          ),
        ),
      ),
  );
}

function createFeishuStoredLaunchContext(
  source: FeishuLaunchInput,
  purpose: "launch" | "recovery",
  actorFeatureSwitches$?: Computed<Promise<FeatureSwitchContext>>,
) {
  return computed(async (get) => {
    const args = "eventId" in source ? source : await get(source);
    if (!args) {
      return undefined;
    }
    const db = get(db$);
    const installerOverrides =
      purpose === "launch"
        ? feishuInstallerOverrideRows(args, Boolean(actorFeatureSwitches$))
        : sql`'[]'::jsonb`;
    const [row] = await db
      .select({
        conversationHistory: chatFeishuContext.conversationHistory,
        messageText: chatFeishuContext.messageText,
        messageFiles: chatFeishuContext.messageFiles,
        chatType: chatFeishuContext.chatType,
        tenantKey: feishuOrgInstallations.feishuTenantKey,
        platform: feishuOrgInstallations.platform,
        installationOrgId: feishuOrgInstallations.orgId,
        installationType: feishuOrgInstallations.installationType,
        setupCompletedAt: feishuOrgInstallations.setupCompletedAt,
        removedAt: feishuOrgInstallations.removedAt,
        ownerUserId: feishuOrgInstallations.ownerUserId,
        chatId: chatFeishuContext.chatId,
        messageId: chatFeishuContext.messageId,
        threadId: chatFeishuContext.threadId,
        replyInThread: chatFeishuContext.replyInThread,
        reactionId: chatFeishuContext.reactionId,
        senderOpenId: chatFeishuContext.senderOpenId,
        connectionId: chatFeishuContext.connectionId,
        connectorSourceId: feishuOrgConnections.connectorId,
        installationId: chatFeishuContext.installationId,
        routeThreadId: feishuChatThreadRoutes.threadId,
        feishuDisplayName: feishuOrgConnections.feishuUserName,
        installerOverrides: installerOverrides.mapWith(
          installerOverridesDecoder,
        ),
      })
      .from(chatEvents)
      .innerJoin(
        chatFeishuContext,
        chatEventContextJoinCondition(
          chatFeishuContext.id,
          chatFeishuContext.chatThreadId,
        ),
      )
      .innerJoin(
        feishuChatThreadRoutes,
        and(
          eq(feishuChatThreadRoutes.chatThreadId, chatEvents.chatThreadId),
          eq(
            feishuChatThreadRoutes.connectionId,
            chatFeishuContext.connectionId,
          ),
          eq(feishuChatThreadRoutes.chatId, chatFeishuContext.chatId),
          eq(feishuChatThreadRoutes.userId, args.userId),
        ),
      )
      .innerJoin(
        feishuOrgConnections,
        and(
          eq(feishuOrgConnections.id, chatFeishuContext.connectionId),
          eq(
            feishuOrgConnections.installationId,
            chatFeishuContext.installationId,
          ),
          eq(feishuOrgConnections.userId, args.userId),
        ),
      )
      .innerJoin(
        feishuOrgInstallations,
        and(
          eq(feishuOrgInstallations.id, chatFeishuContext.installationId),
          feishuAccountOwnerCondition(args),
        ),
      )
      .where(chatEventLaunchWhere(args, "feishu", chatFeishuContext.id))
      .limit(1);
    return row ? { row, args } : undefined;
  });
}

export function createFeishuRecoveryContext(args: IntegrationLaunchSource) {
  const stored$ = createFeishuStoredLaunchContext(args, "recovery");
  return computed(async (get): Promise<FeishuThreadContext> => {
    const stored = await get(stored$);
    return requiredFeishuLaunchContext(stored?.row);
  });
}

export function createFeishuLaunchContext(
  source: FeishuLaunchInput,
  actorFeatureSwitches$?: Computed<Promise<FeatureSwitchContext>>,
) {
  const stored$ = createFeishuStoredLaunchContext(
    source,
    "launch",
    actorFeatureSwitches$,
  );
  return computed(async (get): Promise<FeishuThreadContext> => {
    const stored = await get(stored$);
    if (!stored) {
      return null;
    }
    const { row, args } = stored;
    const availability = feishuInstallationAvailabilityReadPlan({
      ...row,
      orgId: row.installationOrgId,
    });
    if (availability.kind === "resolved") {
      return availability.enabled ? requiredFeishuLaunchContext(row) : null;
    }
    if (
      actorFeatureSwitches$ &&
      row.installationOrgId === args.orgId &&
      availability.scope.userId === args.userId
    ) {
      const enabled = isFeishuInstallationFeatureEnabled(
        availability.scope.installationType,
        await get(actorFeatureSwitches$),
      );
      return enabled ? requiredFeishuLaunchContext(row) : null;
    }
    return isFeishuInstallationFeatureEnabled(
      availability.scope.installationType,
      featureSwitchContextFromRows(
        availability.scope.orgId,
        availability.scope.userId,
        row.installerOverrides,
      ),
    )
      ? requiredFeishuLaunchContext(row)
      : null;
  });
}

export function feishuPromptFromContext(
  context: NonNullable<FeishuThreadContext>,
  featureSwitchContext: FeatureSwitchContext,
) {
  return {
    prompt: context.messageText,
    appendSystemPrompt: buildFeishuSystemPrompt({
      platform: context.platform,
      chatType: context.chatType,
      installationId: context.installationId,
      tenantKey: context.tenantKey,
      chatId: context.chatId,
      threadId: context.threadId,
      messageId: context.messageId,
      senderOpenId: context.senderOpenId,
      integrationNote: resolveIntegrationNotePrompt({
        triggerSource: context.platform,
        featureSwitchContext,
      }),
      history: context.conversationHistory,
    }),
  };
}

export function feishuDeliveryFromContext(
  context: NonNullable<FeishuThreadContext>,
): FeishuDeliveryTarget {
  return {
    installationId: context.installationId,
    connectionId: context.connectionId,
    chatId: context.chatId,
    messageId: context.messageId,
    threadId: context.routeThreadId,
    replyInThread: context.replyInThread,
    ...(context.reactionId ? { reactionId: context.reactionId } : {}),
    files: [...context.messageFiles],
  };
}
