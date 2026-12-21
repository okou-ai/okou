import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import type { HostedSiteMailDraftStatus } from "@okouai/api-contracts/contracts/hosted-site-mail-status";
import { mailDraftStatusSchema } from "@okouai/api-contracts/validators/mail";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { chatThreads } from "@okouai/db/schema/chat-thread";
import { mailDrafts } from "@okouai/db/schema/mail-draft";
import { db$ } from "../external/db";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import type { HostedSiteViewer } from "./hosted-site-sessions.service";

interface MailStatusSitePolicy {
  readonly site: { readonly orgId: string; readonly userId: string };
}

/**
 * Read sanitized send and bounce status for owned mail drafts from a verified
 * hosted-site owner session. Drafts belonging to other users or workspaces are
 * omitted rather than exposed.
 */
export const readHostedSiteMailStatus$ = command(
  async (
    { get, set },
    args: {
      readonly viewer: HostedSiteViewer;
      readonly policy: MailStatusSitePolicy;
      readonly mailDraftIds: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<
    | { readonly status: "unavailable" }
    | {
        readonly status: "ok";
        readonly statuses: Record<string, HostedSiteMailDraftStatus>;
      }
  > => {
    const { viewer, policy } = args;
    if (policy.site.userId !== viewer.userId) {
      return { status: "unavailable" };
    }
    const membership = await set(
      getMemberRoleAndUpdateCache$,
      policy.site.orgId,
      viewer.userId,
      signal,
    );
    if (membership.kind !== "member") {
      return { status: "unavailable" };
    }
    const featureContext = await set(
      loadUserFeatureSwitchContext$,
      policy.site.orgId,
      viewer.userId,
      signal,
    );
    if (
      !isFeatureEnabled(FeatureSwitchKey.HostedSiteMailStatus, featureContext)
    ) {
      return { status: "unavailable" };
    }

    const uniqueIds = [
      ...new Set(
        args.mailDraftIds.map((id) => {
          return id.toLowerCase();
        }),
      ),
    ];
    const rows = await get(db$)
      .select({
        id: mailDrafts.id,
        status: mailDrafts.status,
        sentAt: mailDrafts.sentAt,
        bounces: mailDrafts.bounces,
      })
      .from(mailDrafts)
      .innerJoin(chatThreads, eq(mailDrafts.chatThreadId, chatThreads.id))
      .where(
        and(
          eq(chatThreads.orgId, policy.site.orgId),
          eq(chatThreads.userId, viewer.userId),
          inArray(mailDrafts.id, uniqueIds),
        ),
      );
    signal.throwIfAborted();

    const statuses: Record<string, HostedSiteMailDraftStatus> = {};
    for (const row of rows) {
      const parsedStatus = mailDraftStatusSchema.safeParse(row.status);
      if (!parsedStatus.success) {
        continue;
      }
      const bounces = row.bounces ?? [];
      const bounceReasons = [
        ...new Set(
          bounces.map((bounce) => {
            return bounce.reason;
          }),
        ),
      ];
      statuses[row.id] = {
        status: parsedStatus.data,
        sentAt: row.sentAt ? row.sentAt.toISOString() : null,
        bounced: bounces.length > 0,
        bounceReasons,
      };
    }

    return { status: "ok", statuses };
  },
);
