import { waitUntil } from "../context/wait-until";
import { deliverMarketingRewardEvents$ } from "../services/marketing-reward-event-delivery.service";
import { getStartedContract } from "@okouai/api-contracts/contracts/get-started";
import { getStartedClaims } from "@okouai/db/schema/get-started-claim";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed } from "ccstate";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  dailyCheckinStatus$,
  hasAppCheckins$,
} from "../services/daily-check-in.service";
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
import { ensureGetStartedRewardWallet$ } from "../services/get-started-wallet.service";
import { recordDailyCheckin$ } from "../services/marketing-reward-checkin.service";
import {
  marketingRewardCampaignConfigured,
  readMarketingRewardStatus,
  requestMarketingCheckin,
} from "../external/marketing-reward-campaign";
import { orgPlanCapabilities } from "../services/org-plan-entitlement-read.service";
import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { settle } from "../utils";

const FREE_PLAN_KEY = "limited-free-1";

const orgId$ = computed((get) => {
  return get(organizationAuthContext$).orgId;
});
const planCapabilities$ = orgPlanCapabilities(orgId$);

const featureContext$ = createUserFeatureSwitchContext(
  organizationAuthContext$,
);
const localCheckins$ = computed(async (get) => {
  return isFeatureEnabled(
    FeatureSwitchKey.DailyCheckins,
    await get(featureContext$),
  );
});

const dailyStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { userId } = get(organizationAuthContext$);
  const day = getStartedUtcDay(nowDate());
  if (
    !(await get(localCheckins$)) &&
    !(await set(hasAppCheckins$, userId, signal))
  ) {
    return createErrorResponse("NOT_FOUND", "Daily check-ins are unavailable");
  }
  return {
    status: 200 as const,
    body: await set(dailyCheckinStatus$, userId, day, signal),
  };
});

const status$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  if (!marketingRewardCampaignConfigured()) {
    return createErrorResponse(
      "NOT_FOUND",
      "Get started rewards are not configured",
    );
  }
  const result = await settle(
    readMarketingRewardStatus(
      {
        userId: auth.userId,
        orgId: auth.orgId,
        admin: auth.orgRole === "admin",
      },
      signal,
    ),
  );
  signal.throwIfAborted();
  if (!result.ok) {
    return unavailable();
  }
  const capabilities = await get(planCapabilities$);
  signal.throwIfAborted();
  const visibleQuests =
    capabilities?.planKey === FREE_PLAN_KEY
      ? result.value.quests.filter((quest) => {
          return quest.key !== "invite";
        })
      : result.value.quests;
  // Older clients still use the combined endpoint after signing in on a newer client.
  if (await set(hasAppCheckins$, auth.userId, signal)) {
    const day = getStartedUtcDay(nowDate());
    const { checkedInToday, streak } = await set(
      dailyCheckinStatus$,
      auth.userId,
      day,
      signal,
    );
    return {
      status: 200 as const,
      body: {
        ...result.value,
        claimedToday: checkedInToday,
        checkinStreak: streak,
        quests: visibleQuests.map((quest) => {
          return quest.key === "checkin"
            ? { ...quest, canEarnMore: !checkedInToday }
            : quest;
        }),
      },
    };
  }
  return {
    status: 200 as const,
    body: { ...result.value, quests: visibleQuests },
  };
});

function unavailable() {
  return {
    status: 503 as const,
    body: {
      error: {
        code: "SERVICE_UNAVAILABLE",
        message: "Rewards are temporarily unavailable",
      },
    },
  };
}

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
      useApp: await get(localCheckins$),
    },
    signal,
  );
  if (source === "app") {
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
  }
  await set(ensureGetStartedRewardWallet$, request.orgId, signal);
  waitUntil(
    set(
      deliverMarketingRewardEvents$,
      { jobId: request.id, handlerVersion: 5 },
      signal,
    ),
  );
  if (!marketingRewardCampaignConfigured()) {
    return unavailable();
  }
  // A lost response can follow a committed grant. Recover the original request
  // through the source outbox and financial receipt without funding it locally.
  await settle(requestMarketingCheckin(request, signal));
  signal.throwIfAborted();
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
  if (!current) {
    return {
      status: 202 as const,
      body: { status: "pending" as const, requestId: request.id },
    };
  }
  if (current.status === "pending" || current.status === "reviewing") {
    return {
      status: 202 as const,
      body: { status: "pending" as const, requestId: request.id },
    };
  }
  if (current.status !== "granted") {
    return createErrorResponse(
      "CONFLICT",
      "This check-in is not eligible for credits",
    );
  }
  return { status: 200 as const, body: getStartedClaimResponse(current) };
});

export const getStartedRoutes: readonly RouteEntry[] = [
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
