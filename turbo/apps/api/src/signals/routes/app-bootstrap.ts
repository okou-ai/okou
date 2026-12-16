import { appBootstrapContract } from "@okouai/api-contracts/contracts/app-bootstrap";
import { command, computed } from "ccstate";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { memberOnboardingStatus } from "../services/onboarding.service";
import { bootstrapOrganization } from "../services/org-data.service";
import { currentFeatureGuideResponse$ } from "./feature-guides";
import { userPreferencesResponse$ } from "./user-preferences";

const organization$ = computed((get) => {
  return get(bootstrapOrganization(get(organizationAuthContext$)));
});
const organizationComplete$ = computed(async (get) => {
  return (await get(organization$)).onboardingComplete;
});
const bootstrap$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const [{ org }, onboarding, preferences, featureGuide] = await Promise.all([
    get(organization$),
    get(memberOnboardingStatus(auth, organizationComplete$)),
    get(userPreferencesResponse$),
    get(currentFeatureGuideResponse$),
  ]);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { org, onboarding, preferences, featureGuide },
  };
});

export const appBootstrapRoutes: readonly RouteEntry[] = [
  {
    route: appBootstrapContract.get,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      bootstrap$,
    ),
  },
];
