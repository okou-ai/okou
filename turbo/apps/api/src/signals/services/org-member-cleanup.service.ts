import { removeMemberRemoteAccess$ } from "./remote-sharing";
import { deleteFeishuOwnerAccounts$ } from "./feishu-account-cleanup.service";
import { departedMemberProactiveAutomations } from "./proactive-workflow-owner";
import { deleteOnboardingDraft$ } from "./onboarding-draft.service";
import { deleteTeamsOwnerAccounts$ } from "./teams-workspace-identity.service";
import { deleteWechatOwnerData$ } from "./wechat-owner-cleanup.service";
import { deleteEmailOwnerData$ } from "./email-channel-maintenance.service";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";
import {
  memberReflections,
  proactiveSchedules,
} from "@okouai/db/schema/proactive-schedule";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { userDisabledPaidTools } from "@okouai/db/schema/user-disabled-paid-tools";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { and, eq, exists, inArray, isNull, or } from "drizzle-orm";
import { morningBriefEnrollments } from "@okouai/db/schema/morning-brief-enrollment";
import { nowDate } from "../../lib/time";
import { workflowAutomations } from "@okouai/db/runtime/workflow-automation";
import { googleFormsAutomationCursors } from "@okouai/db/schema/google-forms-event";
import { logger } from "../../lib/log";
import { publishCancelToRunnerGroup } from "../external/realtime";
import { joinAll, tapError } from "../utils";
import type { ReleasedRunSlot } from "./agent-run-terminal-transition.service";
import { memberRunRevocationSql } from "./org-member-run-revocation";
import { parseRawRows } from "../../lib/db-raw-rows";
import { object, string } from "zod";
import { deleteDiscordOrgMemberData$ } from "./discord-owner-cleanup.service";
import { eraseMailNotifications$ } from "./mail-notification.service";
import { publishBrowserInvalidationsForRuns } from "./remote-runtime-wakeup.service";

import { command } from "ccstate";
import { writeDb$ } from "../external/db";

interface OrgMemberCleanupInput {
  readonly orgId: string;
  readonly userId: string;
  readonly membershipId?: string;
}

const disableDepartedMemberAutomations$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly currentTime: Date;
    },
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    // Disabled Forms may be preparing a re-enable outside the database.
    // Touch their observation too so departure rejects that stale publication.
    const disabled = db.$with("disabled_member_automations").as(
      db
        .update(workflowAutomations)
        .set({ enabled: false, updatedAt: args.currentTime })
        .where(
          and(
            eq(workflowAutomations.orgId, args.orgId),
            eq(workflowAutomations.ownerUserId, args.userId),
            isNull(workflowAutomations.officialBlueprintKey),
          ),
        )
        .returning({
          id: workflowAutomations.id,
          eventType: workflowAutomations.eventType,
        }),
    );
    await db
      .with(disabled)
      .delete(googleFormsAutomationCursors)
      .where(
        inArray(
          googleFormsAutomationCursors.automationId,
          db
            .select({ id: disabled.id })
            .from(disabled)
            .where(eq(disabled.eventType, "google-forms-response-submitted")),
        ),
      );
    signal.throwIfAborted();
  },
);

const cleanupMemberMessageIntegrations$ = command(
  async ({ set }, args: OrgMemberCleanupInput, signal: AbortSignal) => {
    await set(eraseMailNotifications$, args, signal);
    signal.throwIfAborted();
    await set(deleteTeamsOwnerAccounts$, { kind: "owner", ...args }, signal);
    await set(deleteFeishuOwnerAccounts$, { kind: "owner", ...args }, signal);
    await set(deleteDiscordOrgMemberData$, args, signal);
    await set(deleteWechatOwnerData$, { kind: "owner", ...args }, signal);
    await set(deleteEmailOwnerData$, { kind: "owner", ...args }, signal);
    signal.throwIfAborted();
  },
);

const deleteMemberInitialization$ = command(
  async ({ set }, args: OrgMemberCleanupInput, signal: AbortSignal) => {
    await set(deleteOnboardingDraft$, args);
    signal.throwIfAborted();
    const db = set(writeDb$);
    // Consume the departed membership's preference and stop its Proactive schedules
    // together. A retry also disarms schedules left without member metadata.
    const removed = db.$with("removed_member_preferences").as(
      db
        .delete(orgMembersMetadata)
        .where(
          and(
            eq(orgMembersMetadata.userId, args.userId),
            eq(orgMembersMetadata.orgId, args.orgId),
          ),
        )
        .returning({ userId: orgMembersMetadata.userId }),
    );
    const removedSchedules = db.$with("removed_proactive_schedules").as(
      db
        .delete(proactiveSchedules)
        .where(
          and(
            eq(proactiveSchedules.orgId, args.orgId),
            eq(proactiveSchedules.userId, args.userId),
          ),
        )
        .returning({ task: proactiveSchedules.task }),
    );
    const removedReflections = db.$with("removed_reflections").as(
      db
        .delete(memberReflections)
        .where(
          and(
            eq(memberReflections.orgId, args.orgId),
            eq(memberReflections.userId, args.userId),
          ),
        )
        .returning({ userId: memberReflections.userId }),
    );
    await db
      .with(removed, removedSchedules, removedReflections)
      .update(workflowAutomations)
      .set({
        enabled: false,
        officialIntendedEnabled: false,
        nextRunAt: null,
        updatedAt: nowDate(),
      })
      .where(departedMemberProactiveAutomations(args));
    signal.throwIfAborted();
  },
);

/** `onSlotsReleased` receives the slots the revoked runs released as soon as
 * the revocation commits, before any other effect of this cleanup. */
export const cleanupOrgMemberResources$ = command(
  async (
    { set },
    args: OrgMemberCleanupInput,
    onSlotsReleased: (slots: readonly ReleasedRunSlot[]) => void,
    signal: AbortSignal,
  ): Promise<void> => {
    const db = set(writeDb$);
    const revoked = await set(commitOrgMemberRunRevocation$, args, signal);
    await notifyRevokedOrgMemberRuns(revoked, onSlotsReleased, signal);
    const remoteConfirmed = await set(removeMemberRemoteAccess$, args, signal);
    await set(cleanupMemberMessageIntegrations$, args, signal);
    const currentTime = nowDate();
    // Ordinary event and schedule automations stop immediately on departure.
    // Built-ins have separate persisted choices handled below.
    await set(
      disableDepartedMemberAutomations$,
      { ...args, currentTime },
      signal,
    );
    signal.throwIfAborted();
    // Preserve the handoff tombstone for a retained enrollment until older releases drain.
    await db
      .update(morningBriefEnrollments)
      .set({
        state: "departed",
        membershipId: args.membershipId ?? morningBriefEnrollments.membershipId,
        updatedAt: currentTime,
      })
      .where(
        and(
          eq(morningBriefEnrollments.orgId, args.orgId),
          eq(morningBriefEnrollments.userId, args.userId),
          args.membershipId
            ? or(
                isNull(morningBriefEnrollments.membershipId),
                eq(morningBriefEnrollments.membershipId, args.membershipId),
              )
            : undefined,
          inArray(morningBriefEnrollments.state, [
            "checking",
            "pending",
            "ineligible",
            "departed",
          ]),
        ),
      );
    signal.throwIfAborted();
    const deletedSlackConnections = db.$with("deleted_slack_connections").as(
      db
        .delete(slackOrgConnections)
        .where(
          and(
            eq(slackOrgConnections.userId, args.userId),
            exists(
              db
                .select({ orgId: slackOrgInstallations.orgId })
                .from(slackOrgInstallations)
                .where(
                  and(
                    eq(slackOrgInstallations.orgId, args.orgId),
                    eq(
                      slackOrgInstallations.slackWorkspaceId,
                      slackOrgConnections.slackWorkspaceId,
                    ),
                  ),
                ),
            ),
          ),
        )
        .returning({ id: slackOrgConnections.id }),
    );
    const deletedMemberCache = db.$with("deleted_member_cache").as(
      db
        .delete(orgMembersCache)
        .where(
          and(
            eq(orgMembersCache.userId, args.userId),
            eq(orgMembersCache.orgId, args.orgId),
          ),
        )
        .returning({ userId: orgMembersCache.userId }),
    );
    await db
      .with(deletedSlackConnections, deletedMemberCache)
      .delete(userDisabledPaidTools)
      .where(
        and(
          eq(userDisabledPaidTools.userId, args.userId),
          eq(userDisabledPaidTools.orgId, args.orgId),
        ),
      );
    signal.throwIfAborted();

    await set(deleteMemberInitialization$, args, signal);
    signal.throwIfAborted();
    if (!remoteConfirmed) {
      throw new Error("Pending remote access revocation for departing member");
    }
  },
);

const revokedMemberRunSchema = object({
  runId: string(),
  orgId: string(),
  runnerGroup: string().nullable(),
  releasedOrgId: string().nullable(),
});

const commitOrgMemberRunRevocation$ = command(
  async (
    { set },
    args: { readonly orgId: string; readonly userId: string },
    _signal: AbortSignal,
  ) => {
    // Membership revocation is a hard authority boundary, including credentials
    // retained by ordinary personal-settings disconnect. Commit revocation before
    // best-effort runner notification or the remaining member resource cleanup.
    const db = set(writeDb$);
    const query = memberRunRevocationSql(args, nowDate(), nowDate());
    // The entry records released slots before observing cancellation, as before.
    return parseRawRows(revokedMemberRunSchema, await db.execute(query));
  },
);

async function notifyRevokedOrgMemberRuns(
  cancelled: readonly {
    readonly runId: string;
    readonly runnerGroup: string | null;
    readonly releasedOrgId: string | null;
  }[],
  onSlotsReleased: (slots: readonly ReleasedRunSlot[]) => void,
  signal: AbortSignal,
): Promise<void> {
  onSlotsReleased(
    cancelled.flatMap((run) => {
      return run.releasedOrgId === null
        ? []
        : [{ runId: run.runId, orgId: run.releasedOrgId }];
    }),
  );
  signal.throwIfAborted();
  await joinAll([
    publishBrowserInvalidationsForRuns(cancelled, null, signal),
    ...cancelled.map(async (run) => {
      if (!run.runnerGroup) {
        return;
      }
      await tapError(
        publishCancelToRunnerGroup(run.runnerGroup, run.runId, "hard"),
        (error) => {
          logger("OrgMemberCleanup").warn(
            "Failed to publish membership-revoked run cancellation",
            { runId: run.runId, error },
          );
        },
      );
    }),
  ]);
  signal.throwIfAborted();
}
