import { command } from "ccstate";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { organizationAuthContext$ } from "../auth/auth-context";
import { bindOrgAuth } from "../auth/auth-route";
import { listAvailableRunModels } from "../services/run-models.service";
import type { RouteEntry } from "../route-entry";

const availableRunModels$ = listAvailableRunModels(organizationAuthContext$);

const listRunModels$ = command(async ({ set }, signal: AbortSignal) => {
  const body = await set(availableRunModels$, signal);
  return { status: 200 as const, body };
});

const listRunModelsRoute = bindOrgAuth({
  acceptAnySandboxCapability: true,
  oauthScope: "okou:chat:read",
});

export const runModelsRoutes: readonly RouteEntry[] = [
  listRunModelsRoute(runModelsMainContract.list, listRunModels$),
];
