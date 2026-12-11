import { computed } from "ccstate";
import { desktopShellAuthorizationContract as contract } from "@okouai/api-contracts/contracts/desktop-shell-authorization";
import { authRoute } from "../auth/auth-route";
import type { RouteEntry } from "../route-entry";

// Shell has no approval of its own: Remote Device access covers it. These
// routes answer as Remote Device mode always has, for older clients that
// still request or show Shell approvals.
// N2: remove, with the contract. Gates (docs/fallback.md section 7):
// - old app -> API: installed iOS builds read and act on Shell cards; an iOS
//   build without them is live and the client-version floor excludes older
//   builds.
// - old runner/sandbox: CLIs from before the legacy pipe commands were
//   removed call `create`; those instances have drained.
const unavailable$ = computed(() => {
  return {
    status: 404 as const,
    body: {
      error: { code: "NOT_FOUND", message: "Shell authorization not found" },
    },
  };
});

const deviceAccessRequired$ = computed(() => {
  return {
    status: 409 as const,
    body: {
      error: {
        code: "REMOTE_DEVICE_ACCESS_REQUIRED",
        message:
          "Shell uses Remote Device access. Find the Desktop connection with okou remote list --json. If access is needed, run okou remote request-access <device-id> --reason <purpose>. Pass the Desktop connection ID as --connection-id to Shell commands.",
      },
    },
  };
});

const human = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;
export const desktopShellAuthorizationRoutes: readonly RouteEntry[] = [
  {
    route: contract.create,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["agent"],
        requiredCapability: "computer-use:shell:write",
      },
      deviceAccessRequired$,
    ),
  },
  { route: contract.get, handler: authRoute(human, unavailable$) },
  { route: contract.approve, handler: authRoute(human, unavailable$) },
  { route: contract.deny, handler: authRoute(human, unavailable$) },
  { route: contract.revoke, handler: authRoute(human, unavailable$) },
];
