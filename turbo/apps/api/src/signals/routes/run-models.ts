import { command } from "ccstate";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { listAvailableRunModels } from "../services/run-models.service";
import type { RouteEntry } from "../route-entry";

const availableRunModels$ = listAvailableRunModels(organizationAuthContext$);

const listRunModels$ = command(async ({ set }, signal: AbortSignal) => {
  const { models } = await set(availableRunModels$, signal);
  // This route is retained for installed native clients. Selection uses the
  // full member catalog, including any enabled personal Grok route.
  return {
    status: 200 as const,
    body: {
      models: models.filter((model) => {
        return model.memberEffective.providerType !== "grok";
      }),
    },
  };
});

export const runModelsRoutes: readonly RouteEntry[] = [
  {
    route: runModelsMainContract.list,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        acceptAnySandboxCapability: true,
        oauthScope: "okou:chat:read",
      },
      listRunModels$,
    ),
  },
];
