import { db$ } from "../external/db";
import {
  MODEL_RECOVERY_ACTION,
  integrationModelRecoveryForDelivery$,
} from "./integration-model-recovery.service";
import {
  featureSwitchContextFromRows,
  userFeatureSwitchRowCondition,
} from "./feature-switch-scope";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import { slackChatThreadRoutes } from "@okouai/db/schema/slack-chat-thread-route";
import { slackChatIngress } from "@okouai/db/schema/slack-chat-ingress";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { and, countDistinct, eq, exists, or, sql } from "drizzle-orm";
import { buildAgentResponseMessage } from "../../lib/slack-blocks";
import { logger } from "../../lib/log";
import { command } from "ccstate";
import { createSlackClient } from "../external/slack-message-client";
import { decryptPersistentSecretValue } from "./crypto.utils";
import {
  loadAdmissionFailureEvent$,
  loadChannelChatDeliveryRunAndEvent$,
  prepareChannelChatDeliveryContent$,
  replyToFooter,
  runChannelChatDeliveryDispatch,
} from "./channel-chat-delivery.service";
import type { SlackDeliveryTarget } from "./slack-chat-callback-payload";

const L = logger("InternalCallbacksSlackChat");

export interface SlackChatDeliveryInput {
  readonly runId: string;
  readonly chatEventId: string;
  readonly target: SlackDeliveryTarget;
}

interface SlackBindingLookupArgs {
  readonly chatThreadId: string;
  readonly userId: string;
  readonly channelId: string;
  readonly threadTs: string;
  readonly routeThreadTs?: string;
  readonly workspaceId?: string;
}

const loadSlackBinding$ = command(
  async ({ get }, args: SlackBindingLookupArgs, signal: AbortSignal) => {
    const [binding] = await get(db$)
      .select({
        slackUserId: slackOrgConnections.slackUserId,
        workspaceId: slackOrgInstallations.slackWorkspaceId,
        installationOrgId: slackOrgInstallations.orgId,
        encryptedBotToken: slackOrgInstallations.encryptedBotToken,
      })
      .from(slackChatThreadRoutes)
      .innerJoin(
        slackOrgConnections,
        eq(slackOrgConnections.id, slackChatThreadRoutes.connectionId),
      )
      .innerJoin(
        slackOrgInstallations,
        eq(
          slackOrgInstallations.slackWorkspaceId,
          args.workspaceId ?? slackOrgConnections.slackWorkspaceId,
        ),
      )
      .where(
        and(
          eq(slackChatThreadRoutes.chatThreadId, args.chatThreadId),
          eq(slackChatThreadRoutes.channelId, args.channelId),
          eq(
            slackChatThreadRoutes.threadTs,
            args.routeThreadTs ?? args.threadTs,
          ),
          eq(slackChatThreadRoutes.userId, args.userId),
          eq(slackOrgConnections.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return binding;
  },
);

const prepareSlackPostTarget$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly channelId: string;
      readonly routeThreadTs: string;
      readonly binding: {
        readonly slackUserId: string;
        readonly workspaceId: string;
        readonly installationOrgId: string | null;
        readonly encryptedBotToken: string;
      };
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const [mentionerRow] = await db
      .select({ count: countDistinct(slackChatThreadRoutes.connectionId) })
      .from(slackChatThreadRoutes)
      .innerJoin(
        slackOrgConnections,
        eq(slackOrgConnections.id, slackChatThreadRoutes.connectionId),
      )
      .where(
        and(
          eq(slackChatThreadRoutes.channelId, args.channelId),
          eq(slackChatThreadRoutes.threadTs, args.routeThreadTs),
          or(
            eq(slackOrgConnections.slackWorkspaceId, args.binding.workspaceId),
            exists(
              db
                .select({ id: slackChatIngress.id })
                .from(slackChatIngress)
                .where(
                  and(
                    eq(slackChatIngress.routeId, slackChatThreadRoutes.id),
                    sql`${slackChatIngress.payload}::jsonb ->> 'team_id' = ${args.binding.workspaceId}`,
                  ),
                ),
            ),
          ),
        ),
      );
    signal.throwIfAborted();
    const featureSwitchRows = await db
      .select({
        userId: userFeatureSwitches.userId,
        switches: userFeatureSwitches.switches,
      })
      .from(userFeatureSwitches)
      .where(
        userFeatureSwitchRowCondition(
          args.binding.installationOrgId ?? args.orgId,
          args.userId,
        ),
      );
    signal.throwIfAborted();
    const featureContext = featureSwitchContextFromRows(
      args.binding.installationOrgId ?? args.orgId,
      args.userId,
      featureSwitchRows,
    );
    const botToken = await decryptPersistentSecretValue(
      args.binding.encryptedBotToken,
      args.binding.installationOrgId ? featureContext : {},
    );
    signal.throwIfAborted();
    const mentionerCount = mentionerRow?.count ?? 0;
    return {
      botToken,
      footerText: replyToFooter(
        mentionerCount > 1 ? `<@${args.binding.slackUserId}>` : undefined,
      ),
    };
  },
);

/** Preserve the provider's actual result after the final cancellation checkpoint. */
const postSlackChatMessage$ = command(
  async (
    _,
    args: {
      readonly botToken: string;
      readonly channelId: string;
      readonly content: string;
      readonly threadTs: string;
      readonly footerText: string | undefined;
      readonly modelRecoveryEventId?: string;
    },
  ): Promise<"delivered"> => {
    // Disable the SDK's automatic retries: a failed reply is logged, not resent.
    const result = await createSlackClient(args.botToken, {
      automaticRetries: false,
    }).postMessage(args.channelId, args.content, {
      threadTs: args.threadTs,
      blocks: [
        ...buildAgentResponseMessage(args.content, args.footerText),
        ...(args.modelRecoveryEventId
          ? [
              {
                type: "actions" as const,
                elements: [
                  {
                    type: "button" as const,
                    action_id: MODEL_RECOVERY_ACTION,
                    text: {
                      type: "plain_text" as const,
                      text: "Switch model",
                    },
                    value: args.modelRecoveryEventId,
                  },
                ],
              },
            ]
          : []),
      ],
    });
    if (result.kind === "slack_error") {
      throw new Error(`Slack API error: ${result.error}`);
    }
    return "delivered";
  },
);

const deliverSlackChatReply$ = command(
  async (
    { set },
    args: SlackChatDeliveryInput,
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    const { run, messageContent, messageError, runFailureId } = await set(
      loadChannelChatDeliveryRunAndEvent$,
      {
        channelLabel: "Slack",
        contextType: "slack",
        runId: args.runId,
        chatEventId: args.chatEventId,
      },
      signal,
    );
    const binding = await set(
      loadSlackBinding$,
      {
        ...args.target,
        chatThreadId: run.chatThreadId,
        userId: run.userId,
      },
      signal,
    );
    if (!binding) {
      return "skipped_revoked";
    }

    const { botToken, footerText } = await set(
      prepareSlackPostTarget$,
      {
        orgId: run.orgId,
        userId: run.userId,
        channelId: args.target.channelId,
        routeThreadTs: args.target.routeThreadTs ?? args.target.threadTs,
        binding,
      },
      signal,
    );
    const { content, modelRecoveryEventId } = await set(
      prepareChannelChatDeliveryContent$,
      {
        ...run,
        chatEventId: args.chatEventId,
        content: messageContent,
        error: messageError,
        runFailureId,
      },
      signal,
    );
    return await set(postSlackChatMessage$, {
      botToken,
      channelId: args.target.channelId,
      content,
      threadTs: args.target.threadTs,
      footerText,
      modelRecoveryEventId,
    });
  },
);

export const dispatchSlackChatDeliveryOnce$ = command(
  async (
    { set },
    args: SlackChatDeliveryInput,
    signal: AbortSignal,
  ): Promise<void> => {
    await runChannelChatDeliveryDispatch(
      {
        actionType: "slack_chat_delivery",
        channelName: "Slack",
        runId: args.runId,
        chatEventId: args.chatEventId,
        log: L,
        logSkippedRevoked: true,
      },
      set(deliverSlackChatReply$, args, signal),
      signal,
    );
  },
);

export const deliverSlackChatAdmissionFailure$ = command(
  async (
    { set },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly channelId: string;
      readonly threadTs: string;
      readonly routeThreadTs?: string;
      readonly workspaceId?: string;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const event = await set(loadAdmissionFailureEvent$, args, signal);
    if (!event) {
      return;
    }
    const binding = await set(loadSlackBinding$, args, signal);
    if (!binding) {
      return;
    }

    const { botToken, footerText } = await set(
      prepareSlackPostTarget$,
      {
        orgId: args.orgId,
        userId: args.userId,
        channelId: args.channelId,
        routeThreadTs: args.routeThreadTs ?? args.threadTs,
        binding,
      },
      signal,
    );
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      { ...args, eventId: args.chatEventId, admissionFailure: true },
      signal,
    );
    await set(postSlackChatMessage$, {
      botToken,
      channelId: args.channelId,
      content: event.content,
      threadTs: args.threadTs,
      footerText,
      modelRecoveryEventId: recovery?.eventId,
    });
  },
);
