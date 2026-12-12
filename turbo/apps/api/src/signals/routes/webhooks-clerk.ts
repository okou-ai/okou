import { syncOrgMemberLimit$ } from "../services/org-member-limit.service";
import { refreshGetStartedTask$ } from "../services/get-started-task-facts.service";
import { acceptGetStartedInvitation$ } from "../services/get-started-invitation-acceptance.service";
import type { AcceptedGetStartedInvitation } from "../services/get-started-invitation-acceptance";
import { initializeMemberMemory$ } from "../services/member-memory-initialization.service";
import { webhookClerkContract } from "@okouai/api-contracts/contracts/webhooks";
import { orgCache } from "@okouai/db/schema/org-cache";
import { command } from "ccstate";

import { optionalEnv } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import { request$ } from "../context/hono";
import { type ClerkWebhookEvent, verifyClerkWebhook } from "../external/clerk";
import { waitUntil } from "../context/wait-until";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { settle, tapError } from "../utils";
import { getOrCreateStripeCustomer$ } from "../services/billing-customer.service";
import { ensureOrgLimitedFreeBootstrap$ } from "../services/org-limited-free-bootstrap.service";
import { isNull } from "drizzle-orm";
import {
  cleanupClerkBannedUser$,
  cleanupClerkDeletedOrgBilling$,
  cleanupClerkDeletedOrgMembership$,
  cleanupClerkDeletedOrg$,
  cleanupClerkDeletedUser$,
} from "../services/webhooks-clerk-cleanup.service";
import { revokeUserCliCredentials$ } from "../services/cli-auth.service";
import { handleUsagePackInvitationAccepted$ } from "../services/usage-pack-invitation-purchase.service";
import {
  deliverWelcomeChatThread$,
  type WelcomeThreadDeliveryOutcome,
} from "../services/welcome-chat-thread.service";

const L = logger("WebhookClerkRoute");

function jsonError(message: string, status: 401 | 503): Response {
  return Response.json({ error: message }, { status });
}

function eventDataId(data: unknown): string | undefined {
  if (
    typeof data === "object" &&
    data !== null &&
    "id" in data &&
    typeof data.id === "string"
  ) {
    return data.id;
  }
  return undefined;
}

function propertyOf(value: unknown, key: string): unknown {
  if (typeof value !== "object" || value === null) {
    return undefined;
  }
  return Reflect.get(value, key);
}

function stringPropertyOf(value: unknown, key: string): string | undefined {
  const property = propertyOf(value, key);
  return typeof property === "string" ? property : undefined;
}

function numberPropertyOf(value: unknown, key: string): number | undefined {
  const property = propertyOf(value, key);
  return typeof property === "number" && Number.isFinite(property)
    ? property
    : undefined;
}

function organizationMembershipIdentity(data: unknown):
  | {
      readonly orgId: string;
      readonly userId: string;
      readonly purchaseId?: string;
      readonly getStartedClaimId?: string;
      readonly createdAt?: Date;
    }
  | undefined {
  const organization = propertyOf(data, "organization");
  const orgId =
    stringPropertyOf(organization, "id") ??
    stringPropertyOf(data, "organization_id");
  const publicUserData =
    propertyOf(data, "publicUserData") ?? propertyOf(data, "public_user_data");
  const userId =
    stringPropertyOf(publicUserData, "userId") ??
    stringPropertyOf(publicUserData, "user_id") ??
    stringPropertyOf(data, "user_id");
  const privateMetadata =
    propertyOf(data, "privateMetadata") ?? propertyOf(data, "private_metadata");
  const purchaseId = stringPropertyOf(
    privateMetadata,
    "usagePackInvitationPurchaseId",
  );
  const getStartedClaimId = stringPropertyOf(
    privateMetadata,
    "getStartedClaimId",
  );
  const createdAt =
    numberPropertyOf(data, "createdAt") ?? numberPropertyOf(data, "created_at");

  return orgId && userId
    ? {
        orgId,
        userId,
        ...(purchaseId ? { purchaseId } : {}),
        ...(getStartedClaimId ? { getStartedClaimId } : {}),
        ...(createdAt === undefined ? {} : { createdAt: new Date(createdAt) }),
      }
    : undefined;
}

function organizationCreatedIdentity(
  data: unknown,
  orgId: string,
):
  | {
      readonly orgId: string;
      readonly userId: string;
      readonly createdAt: Date;
    }
  | undefined {
  const userId =
    stringPropertyOf(data, "createdBy") ??
    stringPropertyOf(data, "created_by") ??
    stringPropertyOf(data, "createdByUserId") ??
    stringPropertyOf(data, "created_by_user_id");
  const createdAtMilliseconds =
    numberPropertyOf(data, "createdAt") ?? numberPropertyOf(data, "created_at");
  const createdAt =
    createdAtMilliseconds === undefined
      ? undefined
      : new Date(createdAtMilliseconds);

  return userId && createdAt && Number.isFinite(createdAt.getTime())
    ? { orgId, userId, createdAt }
    : undefined;
}

interface WelcomeThreadDelivery {
  readonly trigger: string;
  readonly orgId: string;
  readonly userId: string;
  readonly task: Promise<WelcomeThreadDeliveryOutcome>;
}

async function observeWelcomeThreadDelivery(
  args: WelcomeThreadDelivery,
): Promise<void> {
  const delivery = await args.task;
  L.debug("welcome thread delivery outcome", {
    trigger: args.trigger,
    orgId: args.orgId,
    userId: args.userId,
    delivery,
  });
}

/**
 * Welcome delivery is a one-shot registration side effect. A failure is
 * logged independently of the workspace initialization acknowledged by Clerk.
 */
function enqueueWelcomeThreadDelivery(args: WelcomeThreadDelivery): void {
  waitUntil(
    tapError(observeWelcomeThreadDelivery(args), (error) => {
      L.error(`${args.trigger} welcome thread delivery failed`, {
        orgId: args.orgId,
        userId: args.userId,
        error,
      });
    }),
  );
}

function organizationInvitationAcceptedIdentity(data: unknown):
  | {
      readonly orgId: string;
      readonly invitationId: string;
      readonly userId: string;
      readonly acceptedAt: Date;
      readonly normalizedEmail: string;
      readonly purchaseId?: string;
      readonly getStartedClaimId?: string;
    }
  | undefined {
  const orgId = stringPropertyOf(data, "organization_id");
  const invitationId = eventDataId(data);
  const userId = stringPropertyOf(data, "user_id");
  const normalizedEmail = stringPropertyOf(data, "email_address");
  const updatedAt = numberPropertyOf(data, "updated_at");
  const purchaseId = stringPropertyOf(
    propertyOf(data, "private_metadata"),
    "usagePackInvitationPurchaseId",
  );

  const getStartedClaimId = stringPropertyOf(
    propertyOf(data, "private_metadata"),
    "getStartedClaimId",
  );
  return orgId && invitationId && userId && normalizedEmail && updatedAt
    ? {
        orgId,
        invitationId,
        userId,
        acceptedAt: new Date(updatedAt),
        normalizedEmail,
        ...(purchaseId ? { purchaseId } : {}),
        ...(getStartedClaimId ? { getStartedClaimId } : {}),
      }
    : undefined;
}

interface UsagePackInvitationAcceptanceIdentity {
  readonly orgId: string;
  readonly invitationId?: string;
  readonly userId: string;
  readonly acceptedAt: Date;
  readonly normalizedEmail?: string;
  readonly purchaseId?: string;
}

const enqueueUsagePackInvitationAcceptance$ = command(
  (
    { set },
    eventType:
      "organizationInvitation.accepted" | "organizationMembership.created",
    identity: UsagePackInvitationAcceptanceIdentity,
    signal: AbortSignal,
  ): void => {
    waitUntil(
      tapError(
        (async () => {
          const accepted = await set(
            handleUsagePackInvitationAccepted$,
            identity,
            signal,
          );
          if (accepted.marketingRewardEventId) {
            await set(
              refreshGetStartedTask$,
              accepted.marketingRewardEventId,
              signal,
            );
          }
        })(),
        (error) => {
          L.error(`${eventType} activation failed`, {
            orgId: identity.orgId,
            invitationId: identity.invitationId,
            purchaseId: identity.purchaseId,
            userId: identity.userId,
            error,
          });
        },
      ),
    );
  },
);

const handleOrganizationInvitationAcceptedWebhook$ = command(
  ({ set }, data: unknown, signal: AbortSignal): Response => {
    const identity = organizationInvitationAcceptedIdentity(data);
    if (!identity) {
      L.error("organizationInvitation.accepted event missing identity", {
        data,
      });
      return new Response("OK", { status: 200 });
    }
    set(
      enqueueUsagePackInvitationAcceptance$,
      "organizationInvitation.accepted",
      identity,
      signal,
    );
    return new Response("OK", { status: 200 });
  },
);

const handleOrganizationMembershipCreatedWebhook$ = command(
  ({ set }, data: unknown, signal: AbortSignal): Response => {
    const identity = organizationMembershipIdentity(data);
    if (!identity) {
      L.error("organizationMembership.created event missing org/user ID", {
        data,
      });
      return new Response("OK", { status: 200 });
    }
    if (identity.purchaseId) {
      if (identity.createdAt) {
        set(
          enqueueUsagePackInvitationAcceptance$,
          "organizationMembership.created",
          {
            orgId: identity.orgId,
            userId: identity.userId,
            acceptedAt: identity.createdAt,
            purchaseId: identity.purchaseId,
          },
          signal,
        );
      } else {
        L.error(
          "organizationMembership.created paid invitation missing creation time",
          {
            orgId: identity.orgId,
            userId: identity.userId,
            purchaseId: identity.purchaseId,
          },
        );
      }
    }
    // Every new member is owed a welcome, including non-admin invited members.
    enqueueWelcomeThreadDelivery({
      trigger: "organizationMembership.created",
      orgId: identity.orgId,
      userId: identity.userId,
      task: set(
        deliverWelcomeChatThread$,
        { orgId: identity.orgId, userId: identity.userId },
        signal,
      ),
    });
    return new Response("OK", { status: 200 });
  },
);

async function verifiedClerkWebhook(
  request: Request,
): Promise<ClerkWebhookEvent | undefined> {
  const signingSecret = optionalEnv("CLERK_WEBHOOK_SIGNING_SECRET");
  return await tapError(verifyClerkWebhook(request.clone(), { signingSecret }));
}

function missingOrganizationDeletedIdResponse(data: unknown): Response {
  L.error("organization.deleted event missing org ID", { data });
  return new Response("OK", { status: 200 });
}

const handleOrganizationDeletedWebhook$ = command(
  async ({ set }, data: unknown, signal: AbortSignal): Promise<Response> => {
    const orgId = eventDataId(data);
    if (!orgId) {
      return missingOrganizationDeletedIdResponse(data);
    }
    const stopped = await settle(
      set(cleanupClerkDeletedOrg$, orgId, signal),
      signal,
    );
    if (!stopped.ok) {
      L.error("organization.deleted stop failed", {
        orgId,
        error: stopped.error,
      });
      return jsonError("Organization work could not be stopped", 503);
    }
    const billingCleanup = await settle(
      set(cleanupClerkDeletedOrgBilling$, orgId, signal),
      signal,
    );
    if (!billingCleanup.ok) {
      L.error("organization.deleted billing cleanup failed", {
        orgId,
        error: billingCleanup.error,
      });
      return jsonError("Organization billing cleanup failed", 503);
    }

    return new Response("OK", { status: 200 });
  },
);

const handleOrganizationCreatedWebhook$ = command(
  async ({ set }, data: unknown, signal: AbortSignal): Promise<Response> => {
    const orgId = eventDataId(data);
    if (!orgId) {
      L.error("organization.created event missing org ID");
      return new Response("OK", { status: 200 });
    }

    const identity = organizationCreatedIdentity(data, orgId);
    if (identity) {
      const creator = { orgId: identity.orgId, ownerUserId: identity.userId };
      await set(ensureOrgLimitedFreeBootstrap$, creator, signal);
      signal.throwIfAborted();
      // Preserve the authoritative creator even when a directory read cached the name first.
      await set(writeDb$)
        .insert(orgCache)
        .values({
          orgId: identity.orgId,
          name: stringPropertyOf(data, "name") ?? "",
          createdBy: identity.userId,
          cachedAt: nowDate(),
        })
        .onConflictDoUpdate({
          target: orgCache.orgId,
          set: { createdBy: identity.userId },
          setWhere: isNull(orgCache.createdBy),
        });
      signal.throwIfAborted();
      enqueueWelcomeThreadDelivery({
        trigger: "organization.created",
        orgId: identity.orgId,
        userId: identity.userId,
        task: set(deliverWelcomeChatThread$, identity, signal),
      });
    } else {
      L.warn("organization.created event missing creator or creation time", {
        orgId,
      });
    }

    // Clerk delivers this webhook after signup. A non-success response makes
    // provisioning retryable even when Stripe or the local binding is unavailable.
    const customer = await settle(
      set(getOrCreateStripeCustomer$, { orgId }, signal),
      signal,
    );
    signal.throwIfAborted();
    const membershipLimit = await settle(
      set(syncOrgMemberLimit$, orgId, signal),
      signal,
    );
    signal.throwIfAborted();
    if (!customer.ok) {
      L.error("organization.created billing customer provisioning failed", {
        orgId,
        error: customer.error,
      });
      return jsonError(
        "Workspace billing customer could not be provisioned",
        503,
      );
    }
    if (!membershipLimit.ok) {
      L.error("organization.created membership limit provisioning failed", {
        orgId,
        error: membershipLimit.error,
      });
      return jsonError(
        "Workspace membership limit could not be provisioned",
        503,
      );
    }
    return new Response("OK", { status: 200 });
  },
);

const handleOrganizationUpdatedWebhook$ = command(
  async ({ set }, data: unknown, signal: AbortSignal): Promise<Response> => {
    const orgId = eventDataId(data);
    const observedClerkLimit = numberPropertyOf(
      data,
      "max_allowed_memberships",
    );
    if (orgId && observedClerkLimit !== undefined) {
      await set(syncOrgMemberLimit$, orgId, signal, { observedClerkLimit });
      signal.throwIfAborted();
    }
    return new Response("OK", { status: 200 });
  },
);

const handleDeletedUserWebhook$ = command(
  async ({ set }, userId: string, signal: AbortSignal): Promise<Response> => {
    const stopped = await settle(
      set(cleanupClerkDeletedUser$, userId, signal),
      signal,
    );
    if (!stopped.ok) {
      L.error("user.deleted stop failed", { userId, error: stopped.error });
      return jsonError("User work could not be stopped", 503);
    }
    return new Response("OK", { status: 200 });
  },
);

const handleBannedUserWebhook$ = command(
  async ({ set }, userId: string, signal: AbortSignal): Promise<Response> => {
    // Revoke CLI credentials before acknowledging so Clerk redelivers the
    // event when revocation fails; the remaining cleanup runs afterwards.
    const revoked = await settle(
      set(revokeUserCliCredentials$, userId, signal),
      signal,
    );
    if (!revoked.ok) {
      L.error("user.banned CLI credential revocation failed", {
        userId,
        error: revoked.error,
      });
      return jsonError("User credentials could not be revoked", 503);
    }

    waitUntil(
      tapError(set(cleanupClerkBannedUser$, userId, signal), (error) => {
        L.error("user.banned cleanup failed", { userId, error });
      }),
    );
    return new Response("OK", { status: 200 });
  },
);

const acceptInvitationReward$ = command(
  async (
    { set },
    identity: AcceptedGetStartedInvitation | undefined,
    signal: AbortSignal,
  ): Promise<Response | null> => {
    if (!identity) {
      return null;
    }
    const outcome = await settle(
      set(acceptGetStartedInvitation$, identity, signal),
      signal,
    );
    signal.throwIfAborted();
    if (outcome.ok) {
      if (outcome.value) {
        waitUntil(set(refreshGetStartedTask$, outcome.value, signal));
      }
      return null;
    }
    throw outcome.error;
  },
);

const postClerkWebhook$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<Response> => {
    const event = await verifiedClerkWebhook(get(request$).raw);
    signal.throwIfAborted();
    if (!event) {
      return jsonError("Invalid webhook signature", 401);
    }
    L.debug("clerk webhook received", { type: event.type });

    if (event.type === "organization.created") {
      return await set(handleOrganizationCreatedWebhook$, event.data, signal);
    }

    if (event.type === "organization.updated") {
      return await set(handleOrganizationUpdatedWebhook$, event.data, signal);
    }

    if (event.type === "organizationInvitation.accepted") {
      const identity = organizationInvitationAcceptedIdentity(event.data);
      const conflict = await set(acceptInvitationReward$, identity, signal);
      if (conflict) {
        return conflict;
      }
      return set(
        handleOrganizationInvitationAcceptedWebhook$,
        event.data,
        signal,
      );
    }

    if (event.type === "organizationMembership.created") {
      const identity = organizationMembershipIdentity(event.data);
      if (
        identity?.createdAt &&
        (identity.getStartedClaimId || identity.purchaseId)
      ) {
        const conflict = await set(
          acceptInvitationReward$,
          { ...identity, acceptedAt: identity.createdAt },
          signal,
        );
        if (conflict) {
          return conflict;
        }
      }
      if (identity) {
        await set(initializeMemberMemory$, identity, signal);
        signal.throwIfAborted();
      }
      return set(
        handleOrganizationMembershipCreatedWebhook$,
        event.data,
        signal,
      );
    }

    if (event.type === "organization.deleted") {
      return await set(handleOrganizationDeletedWebhook$, event.data, signal);
    }

    if (event.type === "user.deleted") {
      const userId = eventDataId(event.data);
      if (!userId) {
        L.error("user.deleted event missing user ID", { data: event.data });
        return jsonError("User deletion is missing an ID", 503);
      }
      return await set(handleDeletedUserWebhook$, userId, signal);
    }

    if (event.type === "user.banned") {
      const data = propertyOf(event, "data");
      const userId = eventDataId(data);
      if (!userId) {
        L.error("user.banned event missing user ID", { data });
        return new Response("OK", { status: 200 });
      }
      return await set(handleBannedUserWebhook$, userId, signal);
    }

    if (event.type === "organizationMembership.deleted") {
      const identity = organizationMembershipIdentity(event.data);
      if (!identity) {
        L.error("organizationMembership.deleted event missing org/user ID", {
          data: event.data,
        });
        return new Response("OK", { status: 200 });
      }

      waitUntil(
        tapError(
          set(cleanupClerkDeletedOrgMembership$, identity, signal),
          (error) => {
            L.error("organizationMembership.deleted cleanup failed", {
              ...identity,
              error,
            });
          },
        ),
      );
      return new Response("OK", { status: 200 });
    }

    L.debug("ignoring unhandled Clerk event", { type: event.type });
    return new Response("OK", { status: 200 });
  },
);

export const webhooksClerkRoutes: readonly RouteEntry[] = [
  {
    route: webhookClerkContract.post,
    handler: postClerkWebhook$,
  },
];
