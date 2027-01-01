import { command } from "ccstate";
import { runModelsMainContract } from "@okouai/api-contracts/contracts/run-models";
import { isLegacyModelProviderAvailable } from "../../lib/model-provider-config";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { listAvailableRunModels } from "../services/run-models.service";
import type { RouteEntry } from "../route-entry";

const availableRunModels$ = listAvailableRunModels(organizationAuthContext$);

const listRunModels$ = command(async ({ set }, signal: AbortSignal) => {
  const { models } = await set(availableRunModels$, signal);
  return {
    status: 200 as const,
    body: {
      models: models.filter(({ memberEffective }) => {
        const { providerType, runtimeProviderType } = memberEffective;
        return (
          isLegacyModelProviderAvailable(providerType) &&
          (runtimeProviderType === null ||
            isLegacyModelProviderAvailable(runtimeProviderType))
        );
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
