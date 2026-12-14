import { command } from "ccstate";
import { integrationsTelegramUploadInitContract } from "@okouai/api-contracts/contracts/integrations";

import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { preparePresignedUploadedArtifact$ } from "../services/uploaded-artifact.service";
import type { RouteEntry } from "../route-entry";

const initInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  const bodyResult = await get(
    bodyResultOf(integrationsTelegramUploadInitContract.init),
  );
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const { filename, contentType, length } = bodyResult.data;
  return await set(
    preparePresignedUploadedArtifact$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      contentType,
      size: length,
      filename,
    },
    signal,
  );
});

export const integrationsTelegramUploadInitRoutes: readonly RouteEntry[] = [
  {
    route: integrationsTelegramUploadInitContract.init,
    handler: authRoute({ requiredCapability: "telegram:write" }, initInner$),
  },
];
