import { modelListImagePreferenceTransforms } from "@okouai/api-contracts/client-transforms/image-model-preference";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { command } from "ccstate";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { listV2Models } from "../services/v2-models.service";

const v2Models$ = listV2Models(organizationAuthContext$);

const listModels$ = command(async ({ set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const body = await set(v2Models$, signal);
  return { status: 200 as const, body };
});

export const modelsV2Routes: readonly RouteEntry[] = [
  {
    route: modelControlsContract.models,
    responseTransforms: modelListImagePreferenceTransforms,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        acceptAnySandboxCapability: true,
        oauthScope: "okou:chat:read",
      },
      listModels$,
    ),
  },
];
