import { command } from "ccstate";
import {
  clerk$,
  clerkRateLimit,
  clerkReadUnavailable,
  createClerkReadContext,
  isClerkResourceNotFound,
} from "../external/clerk";
import { now } from "../../lib/time";
import { awaitWithSignal, settle } from "../utils";

export function isClerkSessionCheckUnavailable(error: unknown): boolean {
  return clerkReadUnavailable(error) !== null || clerkRateLimit(error) !== null;
}

// Clerk checks cancellation between attempts. Bound the in-flight read too.
async function readPushIdentity<T>(request: Promise<T>, signal: AbortSignal) {
  const result = await settle(awaitWithSignal(request, signal), signal);
  if (result.ok) {
    return result.value;
  }
  if (isClerkResourceNotFound(result.error)) {
    return null;
  }
  throw result.error;
}

export const activeNativePushSession$ = command(
  async (
    { get, set },
    identity: {
      readonly userId: string;
      readonly sessionId: string;
      readonly orgId?: string;
    },
    signal: AbortSignal,
  ) => {
    const session = await readPushIdentity(
      get(clerk$).sessions.getSession(
        identity.sessionId,
        createClerkReadContext(),
        signal,
      ),
      signal,
    );
    const active =
      session !== null &&
      session.id === identity.sessionId &&
      session.userId === identity.userId &&
      session.status === "active" &&
      session.expireAt > now();
    if (!active) {
      return null;
    }
    if (
      identity.orgId &&
      !(await set(
        isPushOrgMember$,
        { userId: identity.userId, orgId: identity.orgId },
        signal,
      ))
    ) {
      return null;
    }
    return session;
  },
);

export const isPushOrgMember$ = command(
  async (
    { get },
    identity: { readonly userId: string; readonly orgId: string },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const memberships = await readPushIdentity(
      get(clerk$).organizations.getOrganizationMembershipList(
        { organizationId: identity.orgId, userId: [identity.userId], limit: 1 },
        createClerkReadContext(),
        signal,
      ),
      signal,
    );
    return (
      memberships !== null &&
      memberships.data.some((membership) => {
        return membership.publicUserData?.userId === identity.userId;
      })
    );
  },
);
