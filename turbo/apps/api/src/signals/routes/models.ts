import { modelListImagePreferenceTransforms } from "@okouai/api-contracts/client-transforms/image-model-preference";
import {
  CLIENT_TYPE_APP,
  CLIENT_TYPE_HEADER,
} from "@okouai/api-contracts/contracts/client-headers";
import { modelControlsContract } from "@okouai/api-contracts/contracts/model-controls";
import { command } from "ccstate";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { request$, setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";
import { supportsFullProviderSet } from "../services/personal-subscription-read";
import { listV2Models } from "../services/v2-models.service";

const v2Models$ = listV2Models(organizationAuthContext$);

const listModels$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const { tokenType } = get(organizationAuthContext$);
  // Web reads the full model contract. Installed clients still have a closed
  // provider enum until their supported builds accept the same set (#61769).
  const fullProviderSet =
    supportsFullProviderSet(tokenType) ||
    (tokenType === "session" &&
      get(request$).header(CLIENT_TYPE_HEADER) === CLIENT_TYPE_APP);
  const body = await set(v2Models$, fullProviderSet, signal);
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
