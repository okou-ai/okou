import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";
import { db$, writeDb$ } from "../external/db";
import { publishMembersSignal$ } from "../external/realtime";

export function feishuOrgChangedAdminReadPlan(orgId: string) {
  return {
    columns: { userId: orgMembersCache.userId },
    condition: and(
      eq(orgMembersCache.orgId, orgId),
      eq(orgMembersCache.role, "admin"),
    ),
  };
}

export function feishuOrgChangedUserIds(
  admins: readonly { readonly userId: string }[],
  ownerUserId: string | null,
  additionalUserIds: readonly string[] = [],
): string[] {
  const userIds = new Set(
    admins.map((admin) => {
      return admin.userId;
    }),
  );
  if (ownerUserId) {
    userIds.add(ownerUserId);
  }
  for (const userId of additionalUserIds) {
    userIds.add(userId);
  }
  return [...userIds];
}

export const publishFeishuOrgChanged$ = command(
  async (
    { get, set },
    args: {
      readonly orgId: string;
      readonly ownerUserId: string | null;
      readonly additionalUserIds?: readonly string[];
      readonly useWriteDb?: boolean;
    },
    signal?: AbortSignal,
  ): Promise<void> => {
    const plan = feishuOrgChangedAdminReadPlan(args.orgId);
    const db = args.useWriteDb ? set(writeDb$) : get(db$);
    const admins = await db
      .select(plan.columns)
      .from(orgMembersCache)
      .where(plan.condition);
    signal?.throwIfAborted();
    const userIds = feishuOrgChangedUserIds(
      admins,
      args.ownerUserId,
      args.additionalUserIds,
    );
    if (userIds.length > 0) {
      await set(publishMembersSignal$, args.orgId, userIds, "feishu:changed");
    }
  },
);
