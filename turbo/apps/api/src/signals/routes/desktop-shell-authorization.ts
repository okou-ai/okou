import { computed } from "ccstate";
import { desktopShellAuthorizationContract as contract } from "@okouai/api-contracts/contracts/desktop-shell-authorization";
import { orgSessionRoute } from "../auth/auth-route";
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

export const desktopShellAuthorizationRoutes: readonly RouteEntry[] = [
  orgSessionRoute(contract.get, unavailable$),
  orgSessionRoute(contract.approve, unavailable$),
  orgSessionRoute(contract.deny, unavailable$),
  orgSessionRoute(contract.revoke, unavailable$),
];
