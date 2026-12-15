import { resolveAudioUploadContentType } from "@okouai/core/upload-content-type";
import { integrationsPhoneUploadInitContract } from "@okouai/api-contracts/contracts/integrations";

import { sanitizeArtifactFilename } from "../../lib/file-url";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { presignedUploadInitHandler } from "./integrations-telegram-upload-init";

export const integrationsPhoneUploadInitRoutes: readonly RouteEntry[] = [
  {
    route: integrationsPhoneUploadInitContract.init,
    handler: authRoute(
      { requiredCapability: "phone:write" },
      presignedUploadInitHandler(
        bodyResultOf(integrationsPhoneUploadInitContract.init),
        {
          resolveContentType: (filename, contentType) => {
            return resolveAudioUploadContentType(
              sanitizeArtifactFilename(filename),
              contentType,
            );
          },
        },
      ),
    ),
  },
];
