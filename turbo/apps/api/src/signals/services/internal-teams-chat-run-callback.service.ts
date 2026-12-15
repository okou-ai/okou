import { integrationModelRecoveryForDelivery$ } from "./integration-model-recovery.service";
import { teamsDeliveryAccess$ } from "./teams-delivery-access.service";
import { db$ } from "../external/db";
import { teamsModelRecoveryCard } from "./teams-model-recovery-card";
import { teamsAccountOwnerCondition } from "./teams-workspace-identity.service";
import { teamsChatThreadRoutes } from "@okouai/db/schema/teams-chat-thread-route";
import { teamsOrgConnections } from "@okouai/db/runtime/teams-org-connection";
import { teamsOrgInstallations } from "@okouai/db/schema/teams-org-installation";
import { and, countDistinct, eq } from "drizzle-orm";
import { logger } from "../../lib/log";
import { command } from "ccstate";
import {
  deleteTeamsReaction,
  sendTeamsMessageReply,
} from "../external/teams-bot-client";
import { settleIncludingAbort } from "../utils";
import {
  loadAdmissionFailureEvent$,
  loadChannelChatDeliveryRunAndEvent$,
  prepareChannelChatDeliveryContent$,
  replyToFooter,
  runChannelChatDeliveryDispatch,
} from "./channel-chat-delivery.service";
import type { TeamsDeliveryTarget } from "./teams-chat-callback-payload";

const L = logger("InternalCallbacksTeamsChat");
const TEAMS_THINKING_REACTION_TYPE = "1f4ad_thoughtballoon";

const loadTeamsBinding$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly chatThreadId: string;
      readonly target: TeamsDeliveryTarget;
    },
    signal: AbortSignal,
  ) => {
    const [binding] = await get(db$)
      .select({
        serviceUrl: teamsOrgInstallations.serviceUrl,
      })
      .from(teamsChatThreadRoutes)
      .innerJoin(
        teamsOrgConnections,
        eq(teamsOrgConnections.id, teamsChatThreadRoutes.connectionId),
      )
      .innerJoin(
        teamsOrgInstallations,
        eq(
          teamsOrgInstallations.teamsTenantId,
          teamsOrgConnections.teamsTenantId,
        ),
      )
      .where(
        and(
          eq(teamsChatThreadRoutes.chatThreadId, args.chatThreadId),
          eq(teamsChatThreadRoutes.conversationId, args.target.conversationId),
          eq(teamsChatThreadRoutes.threadId, args.target.threadId),
          eq(teamsChatThreadRoutes.userId, args.userId),
          eq(teamsChatThreadRoutes.connectionId, args.target.connectionId),
          eq(teamsOrgConnections.userId, args.userId),
          eq(teamsOrgConnections.teamsTenantId, args.target.tenantId),
          teamsAccountOwnerCondition({
            orgId: args.orgId,
            userId: args.userId,
          }),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return binding;
  },
);

function buildTeamsResponseText(args: {
  readonly mainText: string;
  readonly footerText: string | undefined;
}): string {
  return args.footerText
    ? `${args.mainText}\n\n_${args.footerText}_`
    : args.mainText;
}

async function clearTeamsThinkingReaction(
  args: {
    readonly target: TeamsDeliveryTarget;
    readonly serviceUrl: string;
  },
  signal: AbortSignal,
): Promise<void> {
  if (args.target.conversationType === "personal" || !args.target.activityId) {
    return;
  }

  const cleared = await settleIncludingAbort(
    deleteTeamsReaction(
      {
        serviceUrl: args.serviceUrl,
        conversationId: args.target.conversationId,
        activityId: args.target.activityId,
        tenantId: args.target.tenantId,
        reactionType: TEAMS_THINKING_REACTION_TYPE,
      },
      signal,
    ),
  );
  signal.throwIfAborted();
  const error = !cleared.ok
    ? cleared.error
    : cleared.value.kind === "teams-error"
      ? cleared.value.error
      : null;
  if (error !== null) {
    L.warn("Failed to clear canonical Teams thinking reaction", {
      conversationId: args.target.conversationId,
      activityId: args.target.activityId,
      error,
    });
  }
}

const postTeamsChatReply$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly target: TeamsDeliveryTarget;
      readonly installationServiceUrl: string | null;
      readonly content: string;
      readonly modelRecoveryEventId?: string;
    },
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    if (
      !(await set(
        teamsDeliveryAccess$,
        { ...args.target, orgId: args.orgId, userId: args.userId },
        signal,
      ))
    ) {
      return "skipped_revoked";
    }
    const [mentionerRow] = await get(db$)
      .select({ count: countDistinct(teamsChatThreadRoutes.connectionId) })
      .from(teamsChatThreadRoutes)
      .innerJoin(
        teamsOrgConnections,
        eq(teamsOrgConnections.id, teamsChatThreadRoutes.connectionId),
      )
      .where(
        and(
          eq(teamsOrgConnections.teamsTenantId, args.target.tenantId),
          eq(teamsChatThreadRoutes.conversationId, args.target.conversationId),
          eq(teamsChatThreadRoutes.threadId, args.target.threadId),
        ),
      );
    signal.throwIfAborted();
    const replyTo =
      args.target.teamsUserDisplayName ??
      args.target.teamsUserPrincipalName ??
      args.target.teamsUserId;
    const footerText = replyToFooter(
      args.target.conversationType !== "personal" &&
        (mentionerRow?.count ?? 0) > 1
        ? replyTo
        : undefined,
    );
    const serviceUrl =
      args.target.serviceUrl.trim() || args.installationServiceUrl || "";
    if (!serviceUrl) {
      throw new Error("Microsoft Teams serviceUrl is missing");
    }
    const result = await sendTeamsMessageReply(
      {
        serviceUrl,
        conversationId: args.target.conversationId,
        activityId: args.target.activityId ?? undefined,
        tenantId: args.target.tenantId,
        text: buildTeamsResponseText({
          mainText: args.content,
          footerText,
        }),
        ...(args.modelRecoveryEventId
          ? {
              card: teamsModelRecoveryCard(
                args.content,
                args.modelRecoveryEventId,
                footerText,
              ),
            }
          : {}),
      },
      signal,
    );
    signal.throwIfAborted();
    await clearTeamsThinkingReaction(
      {
        target: args.target,
        serviceUrl,
      },
      signal,
    );
    if (result.kind === "teams-error") {
      throw new Error(`Microsoft Teams API error: ${result.error}`);
    }
    return "delivered";
  },
);

const deliverTeamsChatReply$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: TeamsDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<"delivered" | "skipped_revoked"> => {
    const { run, messageContent, messageError, runFailureId } = await set(
      loadChannelChatDeliveryRunAndEvent$,
      {
        channelLabel: "Teams",
        contextType: "teams",
        runId: args.runId,
        chatEventId: args.chatEventId,
      },
      signal,
    );
    const binding = await set(
      loadTeamsBinding$,
      { ...run, target: args.target },
      signal,
    );
    if (!binding) {
      return "skipped_revoked";
    }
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
    return await set(
      postTeamsChatReply$,
      {
        orgId: run.orgId,
        userId: run.userId,
        target: args.target,
        installationServiceUrl: binding.serviceUrl,
        content,
        modelRecoveryEventId,
      },
      signal,
    );
  },
);

export const dispatchTeamsChatDeliveryOnce$ = command(
  async (
    { set },
    args: {
      readonly runId: string;
      readonly chatEventId: string;
      readonly target: TeamsDeliveryTarget;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    await runChannelChatDeliveryDispatch(
      {
        actionType: "teams_chat_delivery",
        channelName: "Teams",
        runId: args.runId,
        chatEventId: args.chatEventId,
        log: L,
        logSkippedRevoked: true,
      },
      set(deliverTeamsChatReply$, args, signal),
      signal,
    );
  },
);

export const deliverTeamsChatAdmissionFailure$ = command(
  async (
    { set },
    args: {
      readonly chatThreadId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly target: TeamsDeliveryTarget;
      readonly chatEventId: string;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const event = await set(loadAdmissionFailureEvent$, args, signal);
    if (!event) {
      return;
    }
    const binding = await set(loadTeamsBinding$, args, signal);
    if (!binding) {
      return;
    }
    const recovery = await set(
      integrationModelRecoveryForDelivery$,
      { ...args, eventId: args.chatEventId, admissionFailure: true },
      signal,
    );
    await set(
      postTeamsChatReply$,
      {
        orgId: args.orgId,
        userId: args.userId,
        target: args.target,
        installationServiceUrl: binding.serviceUrl,
        content: event.content,
        modelRecoveryEventId: recovery?.eventId,
      },
      signal,
    );
  },
);
