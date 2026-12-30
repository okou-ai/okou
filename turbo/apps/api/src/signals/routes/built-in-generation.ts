import { command } from "ccstate";
import { builtInGenerationContract } from "@okouai/api-contracts/contracts/built-in-generation";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf } from "../context/request";
import { notFound } from "../../lib/error";
import type { RouteEntry } from "../route-entry";
import { advanceQwenImages$ } from "../services/qwen-image.service";
import { getBuiltInGenerationJob$ } from "../services/built-in-generation.service";

const builtInGenerationNotFound = notFound("Built-in generation not found");

const generationPathParams$ = pathParamsOf(builtInGenerationContract.get);
const reconcilePathParams$ = pathParamsOf(builtInGenerationContract.reconcile);

const getBuiltInGenerationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(generationPathParams$);
    const job = await set(
      getBuiltInGenerationJob$,
      {
        generationId: params.generationId,
        orgId: auth.orgId,
        userId: auth.userId,
      },
      signal,
    );
    if (!job) {
      return builtInGenerationNotFound;
    }
    return { status: 200 as const, body: job };
  },
);

// GET stays read-only. Only the authenticated owner can advance a pending
// DashScope job. Webhook-driven generations have no matching poll job.
const reconcileBuiltInGenerationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    const { generationId } = get(reconcilePathParams$);
    const owner = { orgId, userId, generationId };
    let job = await set(getBuiltInGenerationJob$, owner, signal);
    if (
      job?.status === "running" &&
      job.type === "image" &&
      (await set(advanceQwenImages$, generationId, signal))
    ) {
      job = await set(getBuiltInGenerationJob$, owner, signal);
    }
    return job
      ? { status: 200 as const, body: job }
      : builtInGenerationNotFound;
  },
);

export const builtInGenerationRoutes: readonly RouteEntry[] = [
  {
    route: builtInGenerationContract.reconcile,
    handler: authRoute(
      {
        requireOrganization: true,
        agentAccess: true,
      },
      reconcileBuiltInGenerationInner$,
    ),
  },
  {
    route: builtInGenerationContract.get,
    handler: authRoute(
      {
        requireOrganization: true,
        agentAccess: true,
      },
      getBuiltInGenerationInner$,
    ),
  },
];
