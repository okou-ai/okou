import { command } from "ccstate";
import { artifactGoogleDriveContract } from "@okouai/api-contracts/contracts/artifact-google-drive";
import {
  artifactChangedTopic,
  type ArtifactChangedPayload,
} from "@okouai/api-contracts/contracts/realtime";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { publishMemberSignal$ } from "../external/realtime";
import { driveArtifactRestriction$ } from "../services/artifact-google-drive-authorization.service";
import { syncArtifactToGoogleDrive$ } from "../services/google-drive-artifact-sync.service";
import type { RouteEntry } from "../route-entry";

const uploadFromChatInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const route = artifactGoogleDriveContract.uploadFromChat;
    const auth = get(organizationAuthContext$);
    const { artifactId } = get(pathParamsOf(route));
    const body = await get(bodyResultOf(route));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const restricted = await get(driveArtifactRestriction$);
    signal.throwIfAborted();
    if (restricted) {
      return restricted;
    }
    const result = await set(
      syncArtifactToGoogleDrive$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        artifactId,
        ...body.data,
        ...(auth.tokenType === "agent" ? { runId: auth.runId } : {}),
      },
      signal,
    );
    if (result.status === 200) {
      await set(publishMemberSignal$, auth, artifactChangedTopic, {
        artifactId,
      } satisfies ArtifactChangedPayload);
    }
    return result;
  },
);

export const chatThreadsArtifactsSyncRoutes: readonly RouteEntry[] = [
  {
    route: artifactGoogleDriveContract.uploadFromChat,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        agentAccess: true,
        accept: ["session", "pat", "agent"],
      },
      uploadFromChatInner$,
    ),
  },
];
