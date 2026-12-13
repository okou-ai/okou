import { onboardingStatusContract } from "@okouai/api-contracts/contracts/onboarding";
import { command } from "ccstate";

import { authContext$ } from "../auth/auth-context";
import { bindAuth } from "../auth/auth-route";
import type { RouteEntry } from "../route-entry";
import { memberOnboardingStatus } from "../services/onboarding.service";

const statusHandler$ = command(async ({ get }, signal: AbortSignal) => {
  const auth = get(authContext$);
  const body = await get(memberOnboardingStatus(auth));
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const statusRoute = bindAuth({});

export const onboardingStatusRoutes: readonly RouteEntry[] = [
  statusRoute(onboardingStatusContract.getStatus, statusHandler$),
];
