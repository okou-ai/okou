import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { and, eq } from "drizzle-orm";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { writeDb$ } from "../external/db";
import { recentlyVerified$ } from "../auth/clerk-session";
import {
  reverificationEnabled$,
  verificationRequired,
} from "../auth/reverification";
import { command } from "ccstate";
import {
  orgContract,
  orgLeaveContract,
} from "@okouai/api-contracts/contracts/org-routes";
import { orgMembersContract } from "@okouai/api-contracts/contracts/org-member-routes";

import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import {
  badRequestMessage,
  notFound,
  providerUnavailable,
  resourceUnavailable,
} from "../../lib/error";
import type { RouteEntry } from "../route-entry";
import { clerkRateLimit } from "../external/clerk";
import {
  createdOrganizationsCount$,
  leaveOrg$,
  orgDetail$,
  orgMembersList$,
  updateOrg$,
} from "../services/org-data.service";
import { settle } from "../utils";

const getOrgInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  if (!auth.orgId) {
    return notFound("Organization not found");
  }
  const org = await set(
    orgDetail$,
    { orgId: auth.orgId, userId: auth.userId, orgRole: auth.orgRole },
    signal,
  );
  signal.throwIfAborted();
  if (!org) {
    return notFound("Organization not found");
  }
  return { status: 200 as const, body: org };
});

const getCreatedOrganizationsCountInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(authContext$);
    const result = await settle(
      set(createdOrganizationsCount$, auth.userId, signal),
      signal,
    );
    if (result.ok) {
      return {
        status: 200 as const,
        body: { createdOrganizationsCount: result.value },
      };
    }

    const rateLimit = clerkRateLimit(result.error);
    if (!rateLimit) {
      throw result.error;
    }
    set(setResHeader$, "Retry-After", String(rateLimit.retryAfterSeconds));
    set(setResHeader$, "Cache-Control", "no-store");
    return providerUnavailable(
      "Organization creation status is temporarily unavailable",
    );
  },
);

const updateOrgInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  if (!auth.orgId) {
    return badRequestMessage("No organization is selected for this request");
  }

  const bodyResult = await get(bodyResultOf(orgContract.update));
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const result = await set(
    updateOrg$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      name: bodyResult.data.name,
    },
    signal,
  );
  signal.throwIfAborted();

  if ("status" in result) {
    return result;
  }

  return {
    status: 200 as const,
    body: {
      id: result.id,
      name: result.name,
      tier: result.tier,
    },
  };
});

const leaveOrgBody$ = bodyResultOf(orgLeaveContract.leave);

const leaveOrgInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(leaveOrgBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const result = await set(
    leaveOrg$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      role: auth.orgRole ?? "member",
    },
    signal,
  );
  signal.throwIfAborted();

  if ("status" in result) {
    return result;
  }

  return { status: 200 as const, body: result };
});

const membersInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(orgMembersContract.members));
  const result = await settle(
    set(
      orgMembersList$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        // Fall back to "member" when the auth context lacks an explicit role
        // (rare: run-scoped tokens whose membership lookup returned no role).
        callerRole: auth.orgRole ?? "member",
        includeManagement: query.view !== "members",
      },
      signal,
    ),
    signal,
  );
  if (result.ok) {
    return { status: 200 as const, body: result.value };
  }

  const rateLimit = clerkRateLimit(result.error);
  if (!rateLimit) {
    throw result.error;
  }
  set(setResHeader$, "Retry-After", String(rateLimit.retryAfterSeconds));
  set(setResHeader$, "Cache-Control", "no-store");
  return providerUnavailable(
    "Organization members are temporarily unavailable",
  );
});

const checkReverification$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const enabled = await get(reverificationEnabled$);
    signal.throwIfAborted();
    const required = enabled && !(await get(recentlyVerified$));
    signal.throwIfAborted();
    return { status: 200 as const, body: { enabled, required } };
  },
);

const setReverification$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return {
        status: 403 as const,
        body: {
          error: {
            code: "FORBIDDEN",
            message: "Only organization admins can change security settings",
          },
        },
      };
    }
    const body = await get(bodyResultOf(orgContract.setReverification));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    // Personal rollout overrides cannot suspend or lock an existing org policy.
    if (body.data.enabled) {
      const features = await set(
        loadUserFeatureSwitchContext$,
        auth.orgId,
        auth.userId,
        signal,
      );
      signal.throwIfAborted();
      if (!isFeatureEnabled(FeatureSwitchKey.OrgReverification, features)) {
        return resourceUnavailable("Reverification enrollment is unavailable");
      }
    } else if (!(await get(recentlyVerified$))) {
      return verificationRequired;
    }
    signal.throwIfAborted();
    const changed = await set(writeDb$)
      .update(orgMetadata)
      .set({ requireReverification: body.data.enabled })
      .from(orgPlanEntitlements)
      .where(
        and(
          eq(orgMetadata.orgId, auth.orgId),
          eq(orgPlanEntitlements.orgId, orgMetadata.orgId),
          eq(orgPlanEntitlements.reverificationAllowed, true),
        ),
      );
    signal.throwIfAborted();
    if (!changed.rowCount) {
      return {
        status: 403 as const,
        body: {
          error: {
            code: "TEAM_REQUIRED",
            message: "Upgrade to Team to manage reverification",
          },
        },
      };
    }
    return { status: 200 as const, body: { enabled: body.data.enabled } };
  },
);

export const orgReadRoutes: readonly RouteEntry[] = [
  {
    route: orgContract.reverification,
    handler: authRoute({ accept: ["session"] }, checkReverification$),
  },
  {
    route: orgContract.setReverification,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      setReverification$,
    ),
  },
  {
    route: orgContract.get,
    handler: authRoute({ acceptAnySandboxCapability: true }, getOrgInner$),
  },
  {
    route: orgContract.createdCount,
    handler: authRoute(
      { accept: ["session"] },
      getCreatedOrganizationsCountInner$,
    ),
  },
  {
    route: orgContract.update,
    handler: authRoute({}, updateOrgInner$),
  },
  {
    route: orgLeaveContract.leave,
    handler: authRoute({ requireOrganization: true }, leaveOrgInner$),
  },
  {
    route: orgMembersContract.members,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        orgAdminOAuth: "read",
      },
      membersInner$,
    ),
  },
];
