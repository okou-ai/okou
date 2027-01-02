import { command } from "ccstate";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import {
  isLegacyModelProviderAvailable,
  isRuntimeModelProviderType,
} from "../../lib/model-provider-config";
import { supportsFullProviderSet } from "../services/personal-subscription-read";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { listAvailableRunModels } from "../services/run-models.service";
import type { RouteEntry } from "../route-entry";

const availableRunModels$ = listAvailableRunModels(organizationAuthContext$);

const listRunModels$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { tokenType } = get(organizationAuthContext$);
  const available = supportsFullProviderSet(tokenType)
    ? isRuntimeModelProviderType
    : isLegacyModelProviderAvailable;
  const { models } = await set(availableRunModels$, signal);
  return {
    status: 200 as const,
    body: {
      models: models.filter(({ memberEffective }) => {
        const { providerType, runtimeProviderType } = memberEffective;
        return (
          available(providerType) &&
          (runtimeProviderType === null || available(runtimeProviderType))
        );
      }),
    },
  };
});

export const runModelsRoutes: readonly RouteEntry[] = [
  {
    route: modelControlsContract.runModels,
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
