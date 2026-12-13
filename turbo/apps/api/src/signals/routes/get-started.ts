import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { command, computed } from "ccstate";
import { dailyCheckinStatus$ } from "../services/daily-check-in.service";
import { queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import { and, eq } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { writeDb$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  getStartedClaimResponse,
  getStartedUtcDay,
} from "../services/get-started-rewards.service";
import { recordDailyCheckin$ } from "../services/marketing-reward-checkin.service";
import {
  readGetStartedProgress$,
  readGetStartedStatus$,
} from "../services/get-started-status.service";
import { orgPlanCapabilities } from "../services/org-plan-entitlement-read.service";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { readConfiguredRewardCatalog } from "../services/reward-catalog";
import { settle } from "../utils";

const FREE_PLAN_KEY = "limited-free-1";

const orgId$ = computed((get) => {
  return get(organizationAuthContext$).orgId;
});
const planCapabilities$ = orgPlanCapabilities(orgId$);

const dailyStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { userId } = get(organizationAuthContext$);
  const day = getStartedUtcDay(nowDate());
  return {
    status: 200 as const,
    body: await set(dailyCheckinStatus$, userId, day, signal),
  };
});

const taskIdentity$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const capabilities = await get(planCapabilities$);
  return {
    userId: auth.userId,
    orgId: auth.orgId,
    admin: auth.orgRole === "admin",
    showInvites: capabilities?.planKey !== FREE_PLAN_KEY,
  };
});

const progress$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const identity = await get(taskIdentity$);
  signal.throwIfAborted();
  const body = await set(readGetStartedProgress$, identity, signal);
  return { status: 200 as const, body };
});

const status$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const identity = await get(taskIdentity$);
  signal.throwIfAborted();
  const catalog = await settle(readConfiguredRewardCatalog());
  signal.throwIfAborted();
  if (!catalog.ok) {
    return createErrorResponse(
      "PROVIDER_UNAVAILABLE",
      "Reward catalog is temporarily unavailable",
    );
  }
  const body = await set(
    readGetStartedStatus$,
    identity,
    catalog.value,
    signal,
  );
  return { status: 200 as const, body };
});

const checkin$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const db = set(writeDb$);
  const at = nowDate();
  const sourceKey = getStartedUtcDay(at);
  const { request, source } = await set(
    recordDailyCheckin$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      requestedAt: at,
    },
    signal,
  );
  if (source === "legacy") {
    const [current] = await db
      .select()
      .from(getStartedClaims)
      .where(
        and(
          eq(getStartedClaims.actorUserId, auth.userId),
          eq(getStartedClaims.questKey, "checkin"),
          eq(getStartedClaims.sourceKey, sourceKey),
        ),
      );
    signal.throwIfAborted();
    if (current?.status === "granted") {
      return { status: 200 as const, body: getStartedClaimResponse(current) };
    }
    if (current?.status === "ineligible" || current?.status === "rejected") {
      return createErrorResponse(
        "CONFLICT",
        "This check-in is not eligible for credits",
      );
    }
  }
  const receipt =
    get(queryOf(getStartedContract.checkin)).receipt === "completion"
      ? await set(dailyCheckinStatus$, auth.userId, sourceKey, signal)
      : undefined;
  return {
    status: 202 as const,
    body: {
      status: "pending" as const,
      requestId: request.id,
      ...(receipt ? { checkin: receipt } : {}),
    },
  };
});

export const getStartedRoutes: readonly RouteEntry[] = [
  {
    route: getStartedContract.progress,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      progress$,
    ),
  },
  {
    route: getStartedContract.dailyCheckin,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      dailyStatus$,
    ),
  },
  {
    route: getStartedContract.status,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      status$,
    ),
  },
  {
    route: getStartedContract.checkin,
    handler: authRoute(
      { requireOrganization: true, missingOrganizationStatus: 401 },
      checkin$,
    ),
  },
];
