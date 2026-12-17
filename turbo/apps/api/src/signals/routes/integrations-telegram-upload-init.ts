import { command, type Computed } from "ccstate";
import { integrationsTelegramUploadInitContract } from "@okouai/api-contracts/contracts/integrations";

import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { preparePresignedUploadedArtifact$ } from "../services/uploaded-artifact.service";
import type { RouteEntry } from "../route-entry";

interface PresignedUploadInitBody {
  readonly filename: string;
  readonly contentType: string;
  readonly length: number;
}

export function presignedUploadInitHandler<TError>(
  body$: Computed<
    Promise<
      | { readonly ok: true; readonly data: PresignedUploadInitBody }
      | { readonly ok: false; readonly response: TError }
    >
  >,
  options?: {
    readonly requireOrganization?: boolean;
    readonly resolveContentType?: (
      filename: string,
      contentType: string,
    ) => string;
  },
) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const auth = options?.requireOrganization
      ? get(organizationAuthContext$)
      : get(authContext$);
    const bodyResult = await get(body$);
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
        contentType: options?.resolveContentType
          ? options.resolveContentType(filename, contentType)
          : contentType,
        size: length,
        filename,
      },
      signal,
    );
  });
}

export const integrationsTelegramUploadInitRoutes: readonly RouteEntry[] = [
  {
    route: integrationsTelegramUploadInitContract.init,
    handler: authRoute(
      { requiredCapability: "telegram:write" },
      presignedUploadInitHandler(
        bodyResultOf(integrationsTelegramUploadInitContract.init),
      ),
    ),
  },
];
