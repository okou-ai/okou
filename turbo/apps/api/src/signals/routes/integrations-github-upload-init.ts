import { command } from "ccstate";
import { integrationsGithubUploadInitContract } from "@okouai/api-contracts/contracts/integrations";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { preparePresignedUploadedArtifact$ } from "../services/uploaded-artifact.service";
import type { RouteEntry } from "../route-entry";

const init$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(
    bodyResultOf(integrationsGithubUploadInitContract.init),
  );
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }

  const body = bodyResult.data;
  return await set(
    preparePresignedUploadedArtifact$,
    {
      userId: auth.userId,
      orgId: auth.orgId,
      contentType: body.contentType,
      size: body.length,
      filename: body.filename,
    },
    signal,
  );
});

const githubWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "github:write",
} as const;

export const integrationsGithubUploadInitRoutes: readonly RouteEntry[] = [
  {
    route: integrationsGithubUploadInitContract.init,
    handler: authRoute(githubWriteAuth, init$),
  },
];
