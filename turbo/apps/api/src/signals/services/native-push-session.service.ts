import { command } from "ccstate";
import {
  clerk$,
  clerkRateLimit,
  clerkReadUnavailable,
  createClerkReadContext,
  isClerkResourceNotFound,
} from "../external/clerk";
import { now } from "../../lib/time";
import { settle } from "../utils";

export function isClerkSessionCheckUnavailable(error: unknown): boolean {
  return clerkReadUnavailable(error) !== null || clerkRateLimit(error) !== null;
}

export const isActiveNativePushSession$ = command(
  async (
    { get, set },
    identity: {
      readonly userId: string;
      readonly sessionId: string;
      readonly orgId?: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const result = await settle(
      get(clerk$).sessions.getSession(
        identity.sessionId,
        createClerkReadContext(),
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      if (isClerkResourceNotFound(result.error)) {
        return false;
      }
      throw result.error;
    }
    const active =
      result.value.id === identity.sessionId &&
      result.value.userId === identity.userId &&
      result.value.status === "active" &&
      result.value.expireAt > now();
    if (!active || !identity.orgId) {
      return active;
    }
    return set(
      isPushOrgMember$,
      { userId: identity.userId, orgId: identity.orgId },
      signal,
    );
  },
);

export const isPushOrgMember$ = command(
  async (
    { get },
    identity: { readonly userId: string; readonly orgId: string },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const memberships = await settle(
      get(clerk$).organizations.getOrganizationMembershipList(
        { organizationId: identity.orgId, userId: [identity.userId], limit: 1 },
        createClerkReadContext(),
        signal,
      ),
      signal,
    );
    if (!memberships.ok) {
      if (isClerkResourceNotFound(memberships.error)) {
        return false;
      }
      throw memberships.error;
    }
    return memberships.value.data.some((membership) => {
      return membership.publicUserData?.userId === identity.userId;
    });
  },
);
