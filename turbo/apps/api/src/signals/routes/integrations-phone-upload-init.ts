import { resolveAudioUploadContentType } from "@okouai/core/upload-content-type";
import { command } from "ccstate";
import { integrationsPhoneUploadInitContract } from "@okouai/api-contracts/contracts/integrations";

import { sanitizeArtifactFilename } from "../../lib/file-url";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { preparePresignedUploadedArtifact$ } from "../services/uploaded-artifact.service";
import type { RouteEntry } from "../route-entry";

const init$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  const bodyResult = await get(
    bodyResultOf(integrationsPhoneUploadInitContract.init),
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
      contentType: resolveAudioUploadContentType(
        sanitizeArtifactFilename(body.filename),
        body.contentType,
      ),
      size: body.length,
      filename: body.filename,
    },
    signal,
  );
});

export const integrationsPhoneUploadInitRoutes: readonly RouteEntry[] = [
  {
    route: integrationsPhoneUploadInitContract.init,
    handler: authRoute({ requiredCapability: "phone:write" }, init$),
  },
];
