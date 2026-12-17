import { integrationsGithubUploadInitContract } from "@okouai/api-contracts/contracts/integrations";

import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { presignedUploadInitHandler } from "./integrations-telegram-upload-init";

const githubWriteAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "github:write",
} as const;

export const integrationsGithubUploadInitRoutes: readonly RouteEntry[] = [
  {
    route: integrationsGithubUploadInitContract.init,
    handler: authRoute(
      githubWriteAuth,
      presignedUploadInitHandler(
        bodyResultOf(integrationsGithubUploadInitContract.init),
        { requireOrganization: true },
      ),
    ),
  },
];
