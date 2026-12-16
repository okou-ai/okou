import { eraseOnboardingDrafts$ } from "./onboarding-draft.service";
import { deletePersonalInstructions$ } from "./personal-instructions.service";
import { deleteWechatOwnerData$ } from "./wechat-owner-cleanup.service";
import { deleteEmailOwnerData$ } from "./email-channel-maintenance.service";
import { usagePackUsdSchema } from "@okouai/api-contracts/contracts/billing";
import {
  orgRoleSchema,
  type OrgMember,
  type OrgMembersResponse,
  type OrgMessageResponse,
  type OrgRole,
} from "@okouai/api-contracts/contracts/org-members";
import {
  type OrgResponse,
  isOrgTier,
} from "@okouai/api-contracts/contracts/orgs";
import { orgCache } from "@okouai/db/schema/org-cache";
import { orgMembersCache } from "@okouai/db/schema/org-members-cache";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import {
  teamComputerLimit,
  type ComputerPolicy,
} from "./computer-access-limit";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { ORG_PLAN_ENTITLEMENT_TIER_VALUES } from "./org-plan-entitlement-tier-values";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { slackOrgConnections } from "@okouai/db/schema/slack-org-connection";
import { slackOrgInstallations } from "@okouai/db/schema/slack-org-installation";
import { usagePackAllocations } from "@okouai/db/schema/usage-pack-subscription";
import { command, computed } from "ccstate";
import { and, eq, inArray, sql } from "drizzle-orm";
import { object, string } from "zod";
import { badRequestMessage, notFound } from "../../lib/error";
import { now, nowDate } from "../../lib/time";
import {
  clerk$,
  createClerkReadContext,
  type ClerkReadContext,
} from "../external/clerk";
import { fetchClerkMembershipRequests } from "../external/clerk-membership-requests";
import {
  listAllOrganizationMemberships,
  listAllPendingOrganizationInvitations,
  listAllUserOrganizationMemberships,
} from "../external/clerk-organization-lists";
import { db$, writeDb$ } from "../external/db";
import { onRejection, settle } from "../utils";
import { scheduleReleasedSlotPicks$ } from "./pick-chat-run.service";
import { cancelEmptyUsagePackSubscription$ } from "./billing-downgrade.service";
import { deleteDiscordOrgData$ } from "./discord-owner-cleanup.service";
import { cancelAndRefundOrgBillingForDeletion$ } from "./org-deletion-billing.service";
import { cleanupOrgMemberResources$ } from "./org-member-cleanup.service";
import {
  cancelUsagePackMemberRemovalReservation$,
  removeUsagePackMemberAllocation$,
  reserveUsagePackMemberRemoval$,
} from "./usage-pack-allocation-change.service";
import { refundUsagePackMemberCredits$ } from "./usage-pack-credit-refund.service";
import { fetchUserProfileMap$ } from "./user-profile-directory.service";

const clerkOrgIdentitySchema = object({
  name: string().nullable().optional(),
  createdBy: string().nullable().optional(),
});

interface OrgIdentity {
  readonly name: string;
  readonly createdBy: string | null;
}

const CACHE_TTL_MS = 60_000;

const forbiddenAccess = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Access denied",
      code: "FORBIDDEN",
    }),
  }),
});

const adminCannotLeave = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Admins cannot leave the organization",
      code: "FORBIDDEN",
    }),
  }),
});

const orgDeleteForbidden = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Only admins can delete the organization",
      code: "FORBIDDEN",
    }),
  }),
});

type OrgUpdateErrorResponse =
  | ReturnType<typeof badRequestMessage>
  | ReturnType<typeof notFound>
  | typeof forbiddenAccess;

type OrgDeleteErrorResponse =
  ReturnType<typeof notFound> | typeof orgDeleteForbidden;

type RemoveOrgMemberErrorResponse =
  | ReturnType<typeof badRequestMessage>
  | ReturnType<typeof notFound>
  | typeof forbiddenAccess;

type UpdateOrgMemberRoleErrorResponse =
  | ReturnType<typeof badRequestMessage>
  | ReturnType<typeof notFound>
  | typeof forbiddenAccess;

interface UpdateOrgArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly name: string;
}

interface LeaveOrgArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly role: OrgRole;
}

interface DeleteOrgArgs {
  readonly orgId: string;
  readonly callerRole: OrgRole | undefined;
}

interface RemoveOrgMemberArgs {
  readonly orgId: string;
  readonly callerUserId: string;
  readonly callerRole: OrgRole;
  readonly email: string;
}

interface UpdateOrgMemberRoleArgs {
  readonly callerUserId: string;
  readonly orgId: string;
  readonly callerRole: OrgRole | undefined;
  readonly targetEmail: string;
  readonly newRole: OrgRole;
}

function isClerkNotFound(error: unknown): boolean {
  if (typeof error !== "object" || error === null) {
    return false;
  }
  return (
    Reflect.get(error, "statusCode") === 404 ||
    Reflect.get(error, "code") === "NOT_FOUND" ||
    Reflect.get(error, "name") === "NotFoundError"
  );
}

interface OrgDetailArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly orgRole?: OrgRole;
}

export const createdOrganizationsCount$ = command(
  async ({ get }, userId: string, signal: AbortSignal): Promise<number> => {
    const client = get(clerk$);
    const memberships = await listAllUserOrganizationMemberships(
      client.users,
      userId,
      createClerkReadContext(),
      signal,
    );
    signal.throwIfAborted();

    return memberships.filter((membership) => {
      return membership.organization.createdBy === userId;
    }).length;
  },
);

function computerAllowance(tier: string, limit: number) {
  const next = isOrgTier(tier)
    ? ORG_PLAN_ENTITLEMENT_TIER_VALUES[tier].computerUpgradeTier
    : null;
  const target = next && ORG_PLAN_ENTITLEMENT_TIER_VALUES[next];
  return {
    computerLimit: limit,
    ...(next && target && target.computerLimit > limit
      ? { computerUpgrade: { tier: next, limit: target.computerLimit } }
      : {}),
  } satisfies Pick<OrgResponse, "computerLimit" | "computerUpgrade">;
}

function orgResponse(
  id: string,
  identity: OrgIdentity,
  role: OrgRole,
  meta:
    | (ComputerPolicy & {
        readonly tier: string;
        readonly requireReverification: boolean;
        readonly computerLimit: number | null;
        readonly reverificationAllowed: boolean | null;
      })
    | undefined,
): OrgResponse {
  const tier = meta?.tier ?? "limited-free-1";
  const computerAccessLimit = teamComputerLimit(meta);
  return {
    id,
    name: identity.name,
    tier,
    ...computerAllowance(
      tier,
      meta?.computerLimit ??
        ORG_PLAN_ENTITLEMENT_TIER_VALUES["limited-free-1"].computerLimit,
    ),
    ...(computerAccessLimit ? { computerAccessLimit } : {}),
    ...(meta?.reverificationAllowed
      ? { requireReverification: meta.requireReverification }
      : {}),
    role,
    createdBy: identity.createdBy ?? undefined,
  };
}

// A cache miss leaves the standalone org read responsible for Clerk and cache fill.
// Keep onboarding available even when the workspace name has not been cached.
export function bootstrapOrganization(args: OrgDetailArgs) {
  return computed(async (get) => {
    const [row] = await get(db$)
      .select({
        name: orgCache.name,
        createdBy: orgCache.createdBy,
        computerLimit: orgPlanEntitlements.computerLimit,
        reverificationAllowed: orgPlanEntitlements.reverificationAllowed,
        planKey: orgPlanEntitlements.planKey,
        planStatus: orgPlanEntitlements.status,
        // Keep nullable fields out of the joined group. Drizzle uses its
        // first column to decide whether the entire metadata row is absent.
        computerAccessHours: orgMetadata.computerAccessHours,
        meta: {
          tier: orgMetadata.tier,
          requireReverification: orgMetadata.requireReverification,
          onboardingComplete: orgMetadata.onboardingComplete,
        },
      })
      .from(sql`(select 1) as s`)
      .leftJoin(orgMetadata, eq(orgMetadata.orgId, args.orgId))
      .leftJoin(orgCache, eq(orgCache.orgId, args.orgId))
      .leftJoin(
        orgPlanEntitlements,
        eq(orgPlanEntitlements.orgId, orgMetadata.orgId),
      );
    return {
      org:
        row?.name && args.orgRole
          ? orgResponse(
              args.orgId,
              { name: row.name, createdBy: row.createdBy },
              args.orgRole,
              row.meta
                ? {
                    ...row.meta,
                    computerAccessHours: row.computerAccessHours,
                    planKey: row.planKey,
                    planStatus: row.planStatus,
                    computerLimit: row.computerLimit,
                    reverificationAllowed: row.reverificationAllowed,
                  }
                : undefined,
            )
          : null,
      onboardingComplete: row?.meta?.onboardingComplete ?? false,
    };
  });
}

export const orgDetail$ = command(
  async (
    { get, set },
    args: OrgDetailArgs,
    signal: AbortSignal,
  ): Promise<OrgResponse | null> => {
    const db = get(db$);

    const [cached, meta, membership] = await Promise.all([
      db
        .select({
          name: orgCache.name,
          createdBy: orgCache.createdBy,
        })
        .from(orgCache)
        .where(eq(orgCache.orgId, args.orgId))
        .limit(1),
      db
        .select({
          computerAccessHours: orgMetadata.computerAccessHours,
          planKey: orgPlanEntitlements.planKey,
          planStatus: orgPlanEntitlements.status,
          tier: orgMetadata.tier,
          computerLimit: orgPlanEntitlements.computerLimit,
          reverificationAllowed: orgPlanEntitlements.reverificationAllowed,
          requireReverification: orgMetadata.requireReverification,
        })
        .from(orgMetadata)
        .leftJoin(
          orgPlanEntitlements,
          eq(orgPlanEntitlements.orgId, orgMetadata.orgId),
        )
        .where(eq(orgMetadata.orgId, args.orgId))
        .limit(1),
      db
        .select({ role: orgMembersCache.role })
        .from(orgMembersCache)
        .where(
          and(
            eq(orgMembersCache.orgId, args.orgId),
            eq(orgMembersCache.userId, args.userId),
          ),
        )
        .limit(1),
    ]);
    signal.throwIfAborted();

    let identity: OrgIdentity | undefined = cached[0];
    if (!identity?.name) {
      const client = get(clerk$);
      const clerkOrgSettled = await settle(
        client.organizations.getOrganization({
          organizationId: args.orgId,
        }),
      );
      signal.throwIfAborted();

      if (!clerkOrgSettled.ok) {
        if (isClerkNotFound(clerkOrgSettled.error)) {
          return null;
        }
        throw clerkOrgSettled.error;
      }
      const clerkOrg = clerkOrgSettled.value;

      const parsed = clerkOrgIdentitySchema.parse(clerkOrg);
      identity = {
        name: parsed.name ?? "",
        createdBy: parsed.createdBy ?? null,
      };

      const now = nowDate();
      const writeDb = set(writeDb$);
      const [savedIdentity] = await writeDb
        .insert(orgCache)
        .values({
          orgId: args.orgId,
          name: identity.name,
          createdBy: identity.createdBy,
          cachedAt: now,
        })
        // Preserve a profile update or fill that won during the Clerk read.
        // A creation webhook can record the creator before a name is available.
        .onConflictDoUpdate({
          target: orgCache.orgId,
          set: {
            name: sql`coalesce(nullif(${orgCache.name}, ''), excluded.name)`,
            createdBy: sql`coalesce(${orgCache.createdBy}, excluded.created_by)`,
          },
        })
        .returning({
          name: orgCache.name,
          createdBy: orgCache.createdBy,
        });
      signal.throwIfAborted();

      if (!savedIdentity) {
        throw new Error("Organization identity cache upsert returned no row");
      }
      identity = savedIdentity;
    }

    const cachedRole = membership[0]?.role;
    const role =
      args.orgRole ??
      (cachedRole ? orgRoleSchema.parse(cachedRole) : undefined);
    if (!role) {
      throw new Error(
        `Missing organization membership role for user ${args.userId} in org ${args.orgId}`,
      );
    }

    return orgResponse(args.orgId, identity, role, meta[0]);
  },
);

export const finalizeOrgMemberRemovalCleanup$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly membershipId?: string;
    },
    requestSignal: AbortSignal,
  ): Promise<void> => {
    const cleanupSignal = new AbortController().signal;
    const emptyCancellation = await set(
      removeUsagePackMemberAllocation$,
      args,
      cleanupSignal,
    );
    if (emptyCancellation) {
      await set(
        cancelEmptyUsagePackSubscription$,
        emptyCancellation,
        cleanupSignal,
      );
    }
    await set(refundUsagePackMemberCredits$, args, cleanupSignal);
    await set(
      cleanupOrgMemberResources$,
      args,
      (slots) => {
        set(scheduleReleasedSlotPicks$, slots, requestSignal);
      },
      cleanupSignal,
    );
  },
);

const removeOrgMembershipWithCleanup$ = command(
  async (
    { get, set },
    args: { readonly orgId: string; readonly userId: string },
    signal: AbortSignal,
  ): Promise<void> => {
    const client = get(clerk$);
    const reservationId = await set(
      reserveUsagePackMemberRemoval$,
      args,
      signal,
    );
    signal.throwIfAborted();
    // Once Clerk accepts the deletion, billing and resource cleanup must finish
    // even if the originating request disconnects.
    await onRejection(
      client.organizations.deleteOrganizationMembership({
        organizationId: args.orgId,
        userId: args.userId,
      }),
      async () => {
        await set(cancelUsagePackMemberRemovalReservation$, reservationId);
      },
    );
    signal.throwIfAborted();
    await set(finalizeOrgMemberRemovalCleanup$, args, signal);
    signal.throwIfAborted();
  },
);

export const leaveOrg$ = command(
  async (
    { set },
    args: LeaveOrgArgs,
    signal: AbortSignal,
  ): Promise<OrgMessageResponse | typeof adminCannotLeave> => {
    if (args.role === "admin") {
      return adminCannotLeave;
    }

    await set(
      removeOrgMembershipWithCleanup$,
      { orgId: args.orgId, userId: args.userId },
      signal,
    );

    return { message: "Left org" };
  },
);

export const removeOrgMember$ = command(
  async (
    { get, set },
    args: RemoveOrgMemberArgs,
    signal: AbortSignal,
  ): Promise<OrgMessageResponse | RemoveOrgMemberErrorResponse> => {
    if (args.callerRole !== "admin") {
      return forbiddenAccess;
    }

    const client = get(clerk$);
    const users = await client.users.getUserList({
      emailAddress: [args.email],
    });
    signal.throwIfAborted();

    const target = users.data[0];
    if (!target) {
      return notFound("Resource not found");
    }

    if (target.id === args.callerUserId) {
      return badRequestMessage("Invalid request");
    }

    const memberships =
      await client.organizations.getOrganizationMembershipList({
        organizationId: args.orgId,
      });
    signal.throwIfAborted();

    const membership = memberships.data.find((entry) => {
      return entry.publicUserData?.userId === target.id;
    });
    if (!membership) {
      return notFound("Resource not found");
    }

    await set(
      removeOrgMembershipWithCleanup$,
      { orgId: args.orgId, userId: target.id },
      signal,
    );

    return { message: `Removed ${args.email} from org` };
  },
);

export const updateOrgMemberRole$ = command(
  async (
    { get },
    args: UpdateOrgMemberRoleArgs,
    signal: AbortSignal,
  ): Promise<OrgMessageResponse | UpdateOrgMemberRoleErrorResponse> => {
    if (args.callerRole !== "admin") {
      return forbiddenAccess;
    }

    const client = get(clerk$);
    const users = await client.users.getUserList({
      emailAddress: [args.targetEmail],
    });
    signal.throwIfAborted();

    const targetUser = users.data[0];
    if (!targetUser) {
      return notFound("Resource not found");
    }

    if (targetUser.id === args.callerUserId) {
      if (args.newRole !== "member") {
        return badRequestMessage("Invalid request");
      }

      const memberships =
        await client.organizations.getOrganizationMembershipList({
          organizationId: args.orgId,
        });
      signal.throwIfAborted();

      const adminCount = memberships.data.filter((membership) => {
        return membership.role === "org:admin";
      }).length;
      if (adminCount < 2) {
        return badRequestMessage("Invalid request");
      }
    }

    await client.organizations.updateOrganizationMembership({
      organizationId: args.orgId,
      userId: targetUser.id,
      role: args.newRole === "admin" ? "org:admin" : "org:member",
    });
    signal.throwIfAborted();

    return { message: `Updated role for ${args.targetEmail}` };
  },
);

export const updateOrg$ = command(
  async (
    { get, set },
    args: UpdateOrgArgs,
    signal: AbortSignal,
  ): Promise<OrgResponse | OrgUpdateErrorResponse> => {
    const db = get(db$);
    const [membership] = await db
      .select({ role: orgMembersCache.role })
      .from(orgMembersCache)
      .where(
        and(
          eq(orgMembersCache.orgId, args.orgId),
          eq(orgMembersCache.userId, args.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (!membership) {
      return forbiddenAccess;
    }

    const client = get(clerk$);
    const clerkOrg = await client.organizations.updateOrganization(args.orgId, {
      name: args.name,
    });
    signal.throwIfAborted();

    const writeDb = set(writeDb$);
    const identity = {
      name: clerkOrg.name,
      createdBy: clerkOrg.createdBy ?? null,
      cachedAt: nowDate(),
    };
    await writeDb
      .insert(orgCache)
      .values({ orgId: args.orgId, ...identity })
      .onConflictDoUpdate({ target: orgCache.orgId, set: identity });
    signal.throwIfAborted();

    const org = await set(
      orgDetail$,
      { orgId: args.orgId, userId: args.userId },
      signal,
    );
    signal.throwIfAborted();

    if (!org) {
      return notFound("Organization not found");
    }

    return org;
  },
);

export const deleteOrg$ = command(
  async (
    { get, set },
    args: DeleteOrgArgs,
    signal: AbortSignal,
  ): Promise<{ readonly message: string } | OrgDeleteErrorResponse> => {
    if (args.callerRole !== "admin") {
      return orgDeleteForbidden;
    }

    const db = get(db$);
    const writeDb = set(writeDb$);
    const client = get(clerk$);
    const [cached] = await db
      .select({ cachedAt: orgCache.cachedAt })
      .from(orgCache)
      .where(eq(orgCache.orgId, args.orgId))
      .limit(1);
    signal.throwIfAborted();
    if (
      !cached ||
      nowDate().getTime() - cached.cachedAt.getTime() >= CACHE_TTL_MS
    ) {
      const clerkOrgSettled = await settle(
        client.organizations.getOrganization({ organizationId: args.orgId }),
        signal,
      );
      if (!clerkOrgSettled.ok) {
        if (isClerkNotFound(clerkOrgSettled.error)) {
          return notFound("Resource not found");
        }
        throw clerkOrgSettled.error;
      }
    }

    const memberships =
      await client.organizations.getOrganizationMembershipList({
        organizationId: args.orgId,
      });
    signal.throwIfAborted();

    const memberUserIds = memberships.data
      .map((membership) => {
        return membership.publicUserData?.userId;
      })
      .filter((userId): userId is string => {
        return Boolean(userId);
      });

    await set(cancelAndRefundOrgBillingForDeletion$, args.orgId, signal);
    signal.throwIfAborted();

    if (memberUserIds.length > 0) {
      const [installation] = await db
        .select({
          slackWorkspaceId: slackOrgInstallations.slackWorkspaceId,
        })
        .from(slackOrgInstallations)
        .where(eq(slackOrgInstallations.orgId, args.orgId))
        .limit(1);
      signal.throwIfAborted();

      if (installation) {
        await writeDb
          .delete(slackOrgConnections)
          .where(
            and(
              inArray(slackOrgConnections.userId, memberUserIds),
              eq(
                slackOrgConnections.slackWorkspaceId,
                installation.slackWorkspaceId,
              ),
            ),
          );
        signal.throwIfAborted();
      }

      await writeDb
        .delete(orgMembersCache)
        .where(
          and(
            inArray(orgMembersCache.userId, memberUserIds),
            eq(orgMembersCache.orgId, args.orgId),
          ),
        );
      signal.throwIfAborted();

      await writeDb
        .delete(orgMembersMetadata)
        .where(
          and(
            inArray(orgMembersMetadata.userId, memberUserIds),
            eq(orgMembersMetadata.orgId, args.orgId),
          ),
        );
      signal.throwIfAborted();
    }

    await set(eraseOnboardingDrafts$, {
      kind: "organization",
      orgId: args.orgId,
    });
    signal.throwIfAborted();
    await client.organizations.deleteOrganization(args.orgId);
    signal.throwIfAborted();
    await set(
      deletePersonalInstructions$,
      { kind: "organization", orgId: args.orgId },
      signal,
    );
    signal.throwIfAborted();
    await set(deleteDiscordOrgData$, args.orgId, signal);
    await set(
      deleteEmailOwnerData$,
      { kind: "organization", orgId: args.orgId },
      signal,
    );
    await set(
      deleteWechatOwnerData$,
      { kind: "organization", orgId: args.orgId },
      signal,
    );
    signal.throwIfAborted();

    return { message: "Organization deleted" };
  },
);

interface OrgMembersListArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly callerRole: OrgRole;
  readonly includeManagement: boolean;
}

function mapClerkOrgRole(clerkRole: string): OrgRole {
  return clerkRole === "org:admin" ? "admin" : "member";
}

function requiredClerkMembershipUserId(
  userId: string | null | undefined,
): string {
  if (!userId) {
    throw new Error("Clerk organization membership is missing its user ID");
  }
  return userId;
}

async function fetchOrgMemberDirectory(
  client: ReturnType<typeof clerk$.read>,
  orgId: string,
  includeInvitations: boolean,
  context: ClerkReadContext,
  signal: AbortSignal,
) {
  const controller = new AbortController();
  const readSignal = AbortSignal.any([signal, controller.signal]);
  const [organization, memberships, invitations] = await onRejection(
    Promise.all([
      client.organizations.getOrganization(
        {
          organizationId: orgId,
        },
        context,
        readSignal,
      ),
      listAllOrganizationMemberships(
        client.organizations,
        orgId,
        context,
        readSignal,
      ),
      includeInvitations
        ? listAllPendingOrganizationInvitations(
            client.organizations,
            orgId,
            context,
            readSignal,
          )
        : [],
    ]),
    () => {
      controller.abort();
    },
  );
  controller.abort();
  signal.throwIfAborted();
  return { organization, memberships, invitations };
}

const fetchOrgMembershipRequests$ = command(
  async (
    { set },
    orgId: string,
    context: ClerkReadContext,
    signal: AbortSignal,
  ): Promise<NonNullable<OrgMembersResponse["membershipRequests"]>> => {
    const requestsData = await fetchClerkMembershipRequests(
      orgId,
      context,
      signal,
    );
    const requestProfiles = await set(
      fetchUserProfileMap$,
      requestsData.map((request) => {
        return request.public_user_data.user_id;
      }),
      context,
      signal,
    );
    return requestsData.map((request) => {
      const userId = request.public_user_data.user_id;
      const profile = requestProfiles.get(userId);
      return {
        id: request.id,
        userId,
        email: profile?.email ?? "",
        firstName: profile?.firstName ?? null,
        lastName: profile?.lastName ?? null,
        imageUrl: profile?.imageUrl ?? "",
        createdAt: new Date(request.created_at).toISOString(),
      };
    });
  },
);

export const orgMembersList$ = command(
  async (
    { get, set },
    args: OrgMembersListArgs,
    signal: AbortSignal,
  ): Promise<OrgMembersResponse> => {
    const client = get(clerk$);
    const db = get(db$);
    const readContext = createClerkReadContext(now);

    const { organization, memberships, invitations } =
      await fetchOrgMemberDirectory(
        client,
        args.orgId,
        args.includeManagement && args.callerRole === "admin",
        readContext,
        signal,
      );
    signal.throwIfAborted();

    const membersWithUserIds = memberships.map((membership) => {
      return {
        membership,
        userId: requiredClerkMembershipUserId(
          membership.publicUserData?.userId,
        ),
      };
    });
    const memberProfiles = await set(
      fetchUserProfileMap$,
      membersWithUserIds.map((member) => {
        return member.userId;
      }),
      readContext,
      signal,
    );
    signal.throwIfAborted();

    const memberList: OrgMember[] = membersWithUserIds.map((member) => {
      const profile = memberProfiles.get(member.userId);
      return {
        userId: member.userId,
        email: profile?.email ?? "",
        firstName: profile?.firstName ?? null,
        lastName: profile?.lastName ?? null,
        imageUrl: profile?.imageUrl ?? "",
        role: mapClerkOrgRole(member.membership.role),
        joinedAt: member.membership.createdAt
          ? new Date(member.membership.createdAt).toISOString()
          : "",
      };
    });

    const memberResponse = {
      name: organization.name,
      role: args.callerRole,
      members: memberList,
      createdAt: new Date(organization.createdAt).toISOString(),
    };
    if (!args.includeManagement) {
      return memberResponse;
    }

    const pendingInvitationIds = invitations.map((invitation) => {
      return invitation.id;
    });
    const pendingInvitationAllocations =
      args.callerRole === "admin" && pendingInvitationIds.length > 0
        ? await db
            .select({
              invitationId: usagePackAllocations.invitationId,
              usagePackUsd: usagePackAllocations.usagePackUsd,
            })
            .from(usagePackAllocations)
            .where(
              and(
                eq(usagePackAllocations.orgId, args.orgId),
                inArray(
                  usagePackAllocations.invitationId,
                  pendingInvitationIds,
                ),
                inArray(usagePackAllocations.status, [
                  "pending_invitation",
                  "paid_pending_invitation",
                ]),
              ),
            )
        : [];
    const usagePackByInvitationId = new Map(
      pendingInvitationAllocations.flatMap((allocation) => {
        return allocation.invitationId
          ? [
              [
                allocation.invitationId,
                usagePackUsdSchema.parse(allocation.usagePackUsd),
              ] as const,
            ]
          : [];
      }),
    );
    const pendingInvitations =
      args.callerRole === "admin"
        ? invitations.map((inv) => {
            const usagePackUsd = usagePackByInvitationId.get(inv.id);
            return {
              id: inv.id,
              email: inv.emailAddress,
              role: mapClerkOrgRole(inv.role),
              createdAt: new Date(inv.createdAt).toISOString(),
              ...(usagePackUsd === undefined ? {} : { usagePackUsd }),
            };
          })
        : [];

    const membershipRequests =
      args.callerRole === "admin"
        ? await set(
            fetchOrgMembershipRequests$,
            args.orgId,
            readContext,
            signal,
          )
        : [];

    return {
      ...memberResponse,
      pendingInvitations,
      membershipRequests,
    };
  },
);
