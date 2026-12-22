import { computerAccessHours } from "@okouai/api-contracts/validators/computer-access";
import { computerAccessLimitAllowed } from "../services/computer-access-limit";
import { auditDetailsSql, auditEventSql } from "../services/audit-event-sql";
import { remoteDeviceStatementTime } from "../services/remote-device-access";
import { and, eq, sql } from "drizzle-orm";
import { orgPlanEntitlements } from "@okouai/db/runtime/org-plan-entitlement";
import { orgMetadata } from "@okouai/db/schema/org-metadata";
import { array, int, object, string, uuid } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import {
  publishComputerAccessLimitChangedSafely$,
  publishComputerUseAccessChangedSafely$,
} from "../external/realtime";
import { writeDb$ } from "../external/db";
import { recentlyVerified$ } from "../auth/clerk-session";
import {
  checkReverification$ as verifyOperation$,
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
    if (
      !body.data.enabled &&
      (await set(verifyOperation$, "disableVerification"))
    ) {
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

const computerAccessLimitResult = object({
  targets: array(
    object({ hostId: uuid(), userId: string(), connectionGeneration: int() }),
  ),
});

const setComputerAccessLimit$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return {
        status: 403 as const,
        body: {
          error: {
            code: "FORBIDDEN",
            message: "Computer access policy management is unavailable",
          },
        },
      };
    }
    const body = await get(bodyResultOf(orgContract.setComputerAccessLimit));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const denied = await set(verifyOperation$, "computerAccessLimit");
    signal.throwIfAborted();
    if (denied) {
      return denied;
    }
    const { limit } = body.data;
    const hours = computerAccessHours[limit];
    const audit = auditEventSql({
      orgId: auth.orgId,
      userId: auth.userId,
      type: "remote_device",
      action: "device.access_limit_changed",
      details: auditDetailsSql({ operation: limit }),
    });
    const [result] = parseRawRows(
      computerAccessLimitResult,
      await set(writeDb$).execute(sql`
        WITH policy AS MATERIALIZED (
          SELECT ${orgMetadata.orgId}, ${orgMetadata.computerAccessHours} AS previous
          FROM ${orgMetadata} JOIN ${orgPlanEntitlements}
            ON ${eq(orgPlanEntitlements.orgId, orgMetadata.orgId)}
          WHERE ${eq(orgMetadata.orgId, auth.orgId)} AND ${computerAccessLimitAllowed}
          FOR UPDATE OF ${orgMetadata}
        ), changed AS (
          UPDATE ${orgMetadata} SET computer_access_hours = ${hours}
          FROM policy WHERE ${orgMetadata.orgId} = policy.org_id
            AND policy.previous IS DISTINCT FROM ${hours}::integer
          RETURNING ${orgMetadata.orgId}, ${orgMetadata.computerAccessHours} AS hours
        )
        SELECT CASE WHEN changed.hours IS NOT NULL AND (previous IS NULL OR changed.hours < previous)
          THEN public.revoke_capped_computer_access(
            policy.org_id, ${remoteDeviceStatementTime()} + changed.hours * interval '1 hour'
          )
          ELSE '[]'::jsonb
        END AS targets, CASE WHEN changed.org_id IS NOT NULL THEN ${audit} END
        FROM policy LEFT JOIN changed ON true
      `),
    );
    signal.throwIfAborted();
    if (!result) {
      return {
        status: 403 as const,
        body: {
          error: {
            code: "TEAM_REQUIRED",
            message: "Upgrade to Team to manage computer access limits",
          },
        },
      };
    }
    for (const target of result.targets) {
      set(publishComputerUseAccessChangedSafely$, {
        ...target,
        orgId: auth.orgId,
      });
    }
    await set(publishComputerAccessLimitChangedSafely$, auth.orgId);
    signal.throwIfAborted();
    return { status: 204 as const, body: undefined };
  },
);

export const orgReadRoutes: readonly RouteEntry[] = [
  {
    route: orgContract.setComputerAccessLimit,
    handler: authRoute(
      { accept: ["session"], requireOrganization: true },
      setComputerAccessLimit$,
    ),
  },
  {
    route: orgContract.verifyConsent,
    handler: authRoute(
      { accept: ["session"], reverify: "oauthConsent" },
      command(() => {
        return { status: 200 as const, body: { ok: true as const } };
      }),
    ),
  },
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
