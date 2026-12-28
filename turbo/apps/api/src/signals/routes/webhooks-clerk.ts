import { requestIO } from "../context/request-io";
import { publishGetStartedTaskRefresh$ } from "../services/get-started-task-facts.service";
import { syncOrgMemberLimit$ } from "../services/org-member-limit.service";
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
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import { bestEffort, safeJsonParse, settle, tapError } from "../utils";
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

function okResponse(): Response {
  return new Response("OK", { status: 200 });
}

function eventDataId(data: unknown): string | undefined {
  return stringPropertyOf(data, "id");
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

function invitationPrivateMetadata(privateMetadata: unknown) {
  const purchaseId = stringPropertyOf(
    privateMetadata,
    "usagePackInvitationPurchaseId",
  );
  const getStartedClaimId = stringPropertyOf(
    privateMetadata,
    "getStartedClaimId",
  );
  return {
    ...(purchaseId ? { purchaseId } : {}),
    ...(getStartedClaimId ? { getStartedClaimId } : {}),
  };
}

function organizationMembershipIdentity(data: unknown) {
  const orgId =
    stringPropertyOf(propertyOf(data, "organization"), "id") ??
    stringPropertyOf(data, "organization_id");
  const publicUserData =
    propertyOf(data, "publicUserData") ?? propertyOf(data, "public_user_data");
  const userId =
    stringPropertyOf(publicUserData, "userId") ??
    stringPropertyOf(publicUserData, "user_id") ??
    stringPropertyOf(data, "user_id");
  const privateMetadata =
    propertyOf(data, "privateMetadata") ?? propertyOf(data, "private_metadata");
  const createdAt =
    numberPropertyOf(data, "createdAt") ?? numberPropertyOf(data, "created_at");

  return orgId && userId
    ? {
        orgId,
        userId,
        ...invitationPrivateMetadata(privateMetadata),
        ...(createdAt === undefined ? {} : { createdAt: new Date(createdAt) }),
      }
    : undefined;
}

function organizationCreatedIdentity(data: unknown, orgId: string) {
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

/**
 * Welcome delivery is a one-shot registration side effect. A failure is
 * logged independently of the workspace initialization acknowledged by Clerk.
 */
async function runWelcomeThreadDelivery(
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

async function deliverWelcome(args: WelcomeThreadDelivery): Promise<void> {
  await bestEffort(
    tapError(runWelcomeThreadDelivery(args), (error) => {
      L.error(`${args.trigger} welcome thread delivery failed`, {
        orgId: args.orgId,
        userId: args.userId,
        error,
      });
    }),
  );
}

function organizationInvitationAcceptedIdentity(data: unknown) {
  const orgId = stringPropertyOf(data, "organization_id");
  const invitationId = eventDataId(data);
  const userId = stringPropertyOf(data, "user_id");
  const normalizedEmail = stringPropertyOf(data, "email_address");
  const updatedAt = numberPropertyOf(data, "updated_at");
  return orgId && invitationId && userId && normalizedEmail && updatedAt
    ? {
        orgId,
        invitationId,
        userId,
        acceptedAt: new Date(updatedAt),
        normalizedEmail,
        ...invitationPrivateMetadata(propertyOf(data, "private_metadata")),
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

const activateUsagePackInvitation$ = command(
  async (
    { set },
    eventType:
      "organizationInvitation.accepted" | "organizationMembership.created",
    identity: UsagePackInvitationAcceptanceIdentity,
    signal: AbortSignal,
  ) => {
    return await runRetryableWebhookStep(
      (async () => {
        const accepted = await set(
          handleUsagePackInvitationAccepted$,
          identity,
          signal,
        );
        if (accepted.getStartedTaskEventId) {
          requestIO().join(
            set(
              publishGetStartedTaskRefresh$,
              accepted.getStartedTaskEventId,
              signal,
            ),
          );
        }
      })(),
      signal,
      `${eventType} activation failed`,
      {
        orgId: identity.orgId,
        invitationId: identity.invitationId,
        purchaseId: identity.purchaseId,
        userId: identity.userId,
      },
      "Could not activate invitation",
    );
  },
);

function retryableErrorResponse(
  outcome:
    { readonly ok: true } | { readonly ok: false; readonly error: unknown },
  logMessage: string,
  context: Record<string, unknown>,
  errorMessage: string,
): Response | null {
  if (outcome.ok) {
    return null;
  }
  L.error(logMessage, { ...context, error: outcome.error });
  return jsonError(errorMessage, 503);
}

async function runRetryableWebhookStep(
  task: Promise<unknown>,
  signal: AbortSignal,
  logMessage: string,
  context: Record<string, unknown>,
  errorMessage: string,
): Promise<Response | null> {
  return retryableErrorResponse(
    await settle(task, signal),
    logMessage,
    context,
    errorMessage,
  );
}

async function verifiedClerkWebhook(
  request: Request,
): Promise<ClerkWebhookEvent | undefined> {
  const signingSecret = optionalEnv("CLERK_WEBHOOK_SIGNING_SECRET");
  return await tapError(verifyClerkWebhook(request.clone(), { signingSecret }));
}

const handleOrganizationDeletedWebhook$ = command(
  async ({ set }, data: unknown, signal: AbortSignal): Promise<Response> => {
    const orgId = eventDataId(data);
    if (!orgId) {
      L.error("organization.deleted event missing org ID", { data });
      return okResponse();
    }
    const stopFailure = await runRetryableWebhookStep(
      set(cleanupClerkDeletedOrg$, orgId, signal),
      signal,
      "organization.deleted stop failed",
      { orgId },
      "Organization work could not be stopped",
    );
    if (stopFailure) {
      return stopFailure;
    }
    const billingFailure = await runRetryableWebhookStep(
      set(cleanupClerkDeletedOrgBilling$, orgId, signal),
      signal,
      "organization.deleted billing cleanup failed",
      { orgId },
      "Organization billing cleanup failed",
    );
    return billingFailure ?? okResponse();
  },
);

const handleOrganizationCreatedWebhook$ = command(
  async ({ set }, data: unknown, signal: AbortSignal): Promise<Response> => {
    const orgId = eventDataId(data);
    if (!orgId) {
      L.error("organization.created event missing org ID");
      return okResponse();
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
      await deliverWelcome({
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
    return (
      retryableErrorResponse(
        customer,
        "organization.created billing customer provisioning failed",
        { orgId },
        "Workspace billing customer could not be provisioned",
      ) ??
      retryableErrorResponse(
        membershipLimit,
        "organization.created membership limit provisioning failed",
        { orgId },
        "Workspace membership limit could not be provisioned",
      ) ??
      okResponse()
    );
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
    return okResponse();
  },
);

const handleDeletedUserWebhook$ = command(
  async ({ set }, userId: string, signal: AbortSignal): Promise<Response> => {
    return (
      (await runRetryableWebhookStep(
        set(cleanupClerkDeletedUser$, userId, signal),
        signal,
        "user.deleted stop failed",
        { userId },
        "User work could not be stopped",
      )) ?? okResponse()
    );
  },
);

const handleBannedUserWebhook$ = command(
  async ({ set }, userId: string, signal: AbortSignal): Promise<Response> => {
    // Revoke CLI credentials before acknowledging so Clerk redelivers the
    // event when revocation fails; the remaining cleanup runs afterwards.
    const revokeFailure = await runRetryableWebhookStep(
      set(revokeUserCliCredentials$, userId, signal),
      signal,
      "user.banned CLI credential revocation failed",
      { userId },
      "User credentials could not be revoked",
    );
    if (revokeFailure) {
      return revokeFailure;
    }

    await bestEffort(
      tapError(set(cleanupClerkBannedUser$, userId, signal), (error) => {
        L.error("user.banned cleanup failed", { userId, error });
      }),
    );
    signal.throwIfAborted();
    return okResponse();
  },
);

const acceptInvitationReward$ = command(
  async (
    { set },
    identity: AcceptedGetStartedInvitation | undefined,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!identity) {
      return;
    }
    const eventId = await set(acceptGetStartedInvitation$, identity, signal);
    if (eventId) {
      requestIO().join(set(publishGetStartedTaskRefresh$, eventId, signal));
    }
    signal.throwIfAborted();
  },
);

const handleOrganizationMembershipCreated$ = command(
  async (
    { set },
    identity: NonNullable<ReturnType<typeof organizationMembershipIdentity>>,
    signal: AbortSignal,
  ): Promise<Response> => {
    if (
      identity.createdAt &&
      (identity.getStartedClaimId || identity.purchaseId)
    ) {
      await set(
        acceptInvitationReward$,
        { ...identity, acceptedAt: identity.createdAt },
        signal,
      );
    }
    await set(initializeMemberMemory$, identity, signal);
    signal.throwIfAborted();
    if (identity.purchaseId) {
      if (identity.createdAt) {
        const error = await set(
          activateUsagePackInvitation$,
          "organizationMembership.created",
          {
            orgId: identity.orgId,
            userId: identity.userId,
            acceptedAt: identity.createdAt,
            purchaseId: identity.purchaseId,
          },
          signal,
        );
        if (error) {
          return error;
        }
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
    await deliverWelcome({
      trigger: "organizationMembership.created",
      orgId: identity.orgId,
      userId: identity.userId,
      task: set(
        deliverWelcomeChatThread$,
        { orgId: identity.orgId, userId: identity.userId },
        signal,
      ),
    });
    signal.throwIfAborted();
    return okResponse();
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
      if (!identity) {
        L.error("organizationInvitation.accepted event missing identity", {
          data: event.data,
        });
        return okResponse();
      }
      await set(acceptInvitationReward$, identity, signal);
      const error = await set(
        activateUsagePackInvitation$,
        "organizationInvitation.accepted",
        identity,
        signal,
      );
      if (error) {
        return error;
      }
      return okResponse();
    }

    if (event.type === "organizationMembership.created") {
      const identity = organizationMembershipIdentity(event.data);
      if (!identity) {
        L.error("organizationMembership.created event missing org/user ID", {
          data: event.data,
        });
        return okResponse();
      }
      return await set(handleOrganizationMembershipCreated$, identity, signal);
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
      const userId = eventDataId(event.data);
      if (!userId) {
        L.error("user.banned event missing user ID", { data: event.data });
        return okResponse();
      }
      return await set(handleBannedUserWebhook$, userId, signal);
    }

    if (event.type === "organizationMembership.deleted") {
      const identity = organizationMembershipIdentity(event.data);
      if (!identity) {
        L.error("organizationMembership.deleted event missing org/user ID", {
          data: event.data,
        });
        return okResponse();
      }

      // Clerk verifies a clone of this body but drops the envelope timestamp.
      // Use the signed event time, not the delivery time of a later retry.
      const timestamp = numberPropertyOf(
        safeJsonParse(await get(request$).raw.text()),
        "timestamp",
      );
      signal.throwIfAborted();
      await bestEffort(
        tapError(
          set(
            cleanupClerkDeletedOrgMembership$,
            {
              ...identity,
              removedAt:
                timestamp === undefined ? undefined : new Date(timestamp),
            },
            signal,
          ),
          (error) => {
            L.error("organizationMembership.deleted cleanup failed", {
              ...identity,
              error,
            });
          },
        ),
      );
      signal.throwIfAborted();
      return okResponse();
    }

    L.debug("ignoring unhandled Clerk event", { type: event.type });
    return okResponse();
  },
);

export const webhooksClerkRoutes: readonly RouteEntry[] = [
  {
    route: webhookClerkContract.post,
    handler: postClerkWebhook$,
  },
];
