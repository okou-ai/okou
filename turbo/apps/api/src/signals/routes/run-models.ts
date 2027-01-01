import { command } from "ccstate";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { isRuntimeModelProviderType } from "../../lib/model-provider-config";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { listAvailableRunModels } from "../services/run-models.service";
import type { RouteEntry } from "../route-entry";

const availableRunModels$ = listAvailableRunModels(organizationAuthContext$);

const listRunModels$ = command(async ({ set }, signal: AbortSignal) => {
  const { models } = await set(availableRunModels$, signal);
  // Installed native clients only understand the runnable providers.
  return {
    status: 200 as const,
    body: {
      models: models.filter((model) => {
        return isRuntimeModelProviderType(model.memberEffective.providerType);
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
