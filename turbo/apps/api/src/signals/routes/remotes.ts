import { isAndroidHost } from "@okouai/api-contracts/contracts/node-tunnel";
import { remotesContract } from "@okouai/api-contracts/contracts/remotes";
import { command } from "ccstate";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { listComputerUseHosts$ } from "../services/computer-use.service";
import {
  cappedBaseConcurrencyLimit,
  loadActivePaidConcurrencySlots$,
  totalConcurrencyLimit,
} from "../services/org-concurrency-entitlements.service";
import { loadOrgPlanCapabilities$ } from "../services/org-plan-entitlement-read.service";

const overview$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const auth = get(organizationAuthContext$);
  const owner = { orgId: auth.orgId, userId: auth.userId };
  const [hosts, capabilities, paidSlots] = await Promise.all([
    set(listComputerUseHosts$, owner, signal),
    set(loadOrgPlanCapabilities$, owner.orgId),
    set(loadActivePaidConcurrencySlots$, owner.orgId),
  ]);
  signal.throwIfAborted();

  // Match the owner inventory's current-membership admission.
  return {
    status: 200 as const,
    body: {
      // This overview lists targets for general computer use.
      computerUseHosts: hosts.hosts
        .filter((host) => {
          return !isAndroidHost(host.supportedCapabilities);
        })
        .map((host) => {
          return {
            id: host.id,
            hostName: host.hostName ?? host.displayName,
            displayName: host.displayName,
            lastSeenAt: host.lastSeenAt,
            status: host.status,
          };
        }),
      // Use the same capacity calculation as managed browser admission. Do not
      // confuse this with free slots, session state or the user's preference.
      cloudBrowserAvailable:
        capabilities !== null &&
        totalConcurrencyLimit({
          baseLimit: cappedBaseConcurrencyLimit(
            capabilities.baseConcurrencyLimit,
          ),
          paidSlots,
        }) > 0,
      cloudBrowserEnabledByDefault: true,
      sshHosts: [],
      vncHosts: [],
    },
  };
});

export const remotesRoutes: readonly RouteEntry[] = [
  {
    route: remotesContract.overview,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session"],
      },
      overview$,
    ),
  },
];
