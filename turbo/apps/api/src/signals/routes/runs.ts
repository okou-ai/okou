import { command, computed } from "ccstate";
import { runsQueueContract } from "@okouai/api-contracts/contracts/run-routes";
import { runWssContract } from "@okouai/api-contracts/contracts/run-wss";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute, bindAuth } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { pathParamsOf } from "../context/request";
import {
  agentRunQueueStatus,
  organizationTier,
} from "../services/agent-runs.service";
import { bootstrapRunWss$ } from "../services/run-wss.service";
import type { RouteEntry } from "../route-entry";

const runReadAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "agent-run:read",
} as const;

const getRunQueueInner$ = computed(async (get) => {
  const auth = get(organizationAuthContext$);
  const orgTier = await get(organizationTier(auth.orgId));
  const queue = await get(
    agentRunQueueStatus({
      userId: auth.userId,
      orgId: auth.orgId,
      orgTier,
    }),
  );
  return { status: 200 as const, body: queue };
});

const bootstrapWssParams$ = pathParamsOf(runWssContract.bootstrap);
const bootstrapWss$ = authRoute(
  { ...runReadAuth, accept: ["session", "pat"] },
  command(async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    const { id: runId } = get(bootstrapWssParams$);
    return await set(bootstrapRunWss$, { runId, orgId, userId }, signal);
  }),
);
const bootstrapWssNoStore$ = command(async ({ set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return await set(bootstrapWss$, signal);
});

const runReadRoute = bindAuth(runReadAuth);

export const runsRoutes: readonly RouteEntry[] = [
  { route: runWssContract.bootstrap, handler: bootstrapWssNoStore$ },
  runReadRoute(runsQueueContract.getQueue, getRunQueueInner$),
];
