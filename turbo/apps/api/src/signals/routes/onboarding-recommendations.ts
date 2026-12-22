import { onboardingRecommendationContract } from "@okouai/api-contracts/contracts/onboarding";
import { command } from "ccstate";

import { notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import type { RouteEntry } from "../route-entry";
import {
  executeOnboardingRecommendationWork$,
  ONBOARDING_RECOMMENDATION_WORK_TIMEOUT_MS,
  onboardingRecommendationStatus,
  startOnboardingRecommendation$,
} from "../services/onboarding-recommendation.service";
import { awaitWithSignal } from "../utils";

const startBody$ = bodyResultOf(onboardingRecommendationContract.start);
const getParams$ = pathParamsOf(onboardingRecommendationContract.get);

const start$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await get(startBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const auth = get(organizationAuthContext$);
  const result = await set(
    startOnboardingRecommendation$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      industry: body.data.industry,
      locale: body.data.locale,
    },
    signal,
  );
  signal.throwIfAborted();
  const workSignal = AbortSignal.timeout(
    ONBOARDING_RECOMMENDATION_WORK_TIMEOUT_MS,
  );
  const work = set(
    executeOnboardingRecommendationWork$,
    { jobId: result.jobId },
    workSignal,
  );
  waitUntil(
    "execute_onboarding_recommendations",
    awaitWithSignal(work, workSignal),
  );
  return { status: 202 as const, body: result };
});

const get$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const status = await get(
    onboardingRecommendationStatus({
      jobId: get(getParams$).jobId,
      orgId: auth.orgId,
      userId: auth.userId,
    }),
  );
  signal.throwIfAborted();
  return status === null
    ? notFound("Onboarding recommendation not found")
    : { status: 200 as const, body: status };
});

const onboardingRecommendationAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

export const onboardingRecommendationRoutes: readonly RouteEntry[] = [
  {
    route: onboardingRecommendationContract.start,
    handler: authRoute(onboardingRecommendationAuth, start$),
  },
  {
    route: onboardingRecommendationContract.get,
    handler: authRoute(onboardingRecommendationAuth, get$),
  },
];
