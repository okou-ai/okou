import { computed } from "ccstate";
import { desktopShellAuthorizationContract as contract } from "@okouai/api-contracts/contracts/desktop-shell-authorization";
import { authRoute } from "../auth/auth-route";
import type { RouteEntry } from "../route-entry";

// Installed iOS clients still read and act on Shell cards. Retire these
// responses when the App Store floor excludes those builds.
const unavailable$ = computed(() => {
  return {
    status: 404 as const,
    body: {
      error: { code: "NOT_FOUND", message: "Shell authorization not found" },
    },
  };
});

const human = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;
export const desktopShellAuthorizationRoutes: readonly RouteEntry[] = [
  { route: contract.get, handler: authRoute(human, unavailable$) },
  { route: contract.approve, handler: authRoute(human, unavailable$) },
  { route: contract.deny, handler: authRoute(human, unavailable$) },
  { route: contract.revoke, handler: authRoute(human, unavailable$) },
];
