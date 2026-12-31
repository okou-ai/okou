import { command } from "ccstate";
import { v5 as uuidv5 } from "uuid";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { badRequestMessage, conflict, notConfigured } from "../../lib/error";
import { currentRequestRuntime } from "../../lib/request-runtime";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";
import {
  completePrivateArtifact$,
  reservePrivateArtifact$,
} from "../services/private-artifact-storage.service";

const uploadVoiceRecording$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const { orgId, userId } = get(organizationAuthContext$);
    const body = await get(bodyResultOf(uploadsContract.voice));
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const patch = body.data;
    const storage = currentRequestRuntime()?.storage;
    const uploads = storage?.VOICE_UPLOADS;
    if (!uploads || !storage.PRIVATE_ARTIFACTS_BUCKET) {
      return notConfigured("Voice staging is unavailable");
    }
    if (!patch.discard) {
      const suspended = await set(rejectSuspendedOrg$, orgId, signal);
      if (suspended) {
        return suspended;
      }
    }
    const name = JSON.stringify([orgId, userId, patch.recordingId]);
    const session = uploads.idFromName(name);
    // Derive the private file identity from the server-owned namespace. Never
    // let the client choose a destination key or reuse another owner's upload.
    const id = uuidv5("voice:" + session.toString(), uuidv5.URL);
    const contentType = "audio/ogg";
    const target =
      patch.samples !== undefined && !patch.discard
        ? await set(
            reservePrivateArtifact$,
            { id, userId, orgId, contentType, filename: "voice.ogg" },
            signal,
          )
        : undefined;
    signal.throwIfAborted();
    const response = await uploads
      .get(session)
      .fetch("https://voice.internal/" + (target?.key ?? ""), {
        method: "PATCH",
        body: JSON.stringify(patch),
      });
    signal.throwIfAborted();
    if (response.status === 409) {
      return conflict("Recording upload position changed");
    }
    if (response.status === 400) {
      return badRequestMessage("Invalid Opus recording");
    }
    if (!response.ok) {
      throw new Error("Voice storage failed");
    }
    const receipt = uploadsContract.voice.responses[200].parse(
      await response.json(),
    );
    signal.throwIfAborted();
    if (target) {
      if (!receipt.size) {
        throw new Error("Voice upload did not finish");
      }
      await set(
        completePrivateArtifact$,
        { id, contentType, size: receipt.size, url: null },
        signal,
      );
      return { status: 200 as const, body: { ...receipt, fileId: id } };
    }
    return { status: 200 as const, body: receipt };
  },
);

export const uploadsVoiceRoutes: readonly RouteEntry[] = [
  {
    route: uploadsContract.voice,
    handler: authRoute(
      {
        accept: ["session"],
        requireOrganization: true,
        missingOrganizationStatus: 401,
      },
      uploadVoiceRecording$,
    ),
  },
];

// Mounted only in the authenticated MCP tool app. The public PATCH stays session-only.
export const mcpVoiceUploadRoutes: readonly RouteEntry[] = [
  {
    route: uploadsContract.voice,
    handler: authRoute(
      {
        requireOrganization: true,
        accept: ["oauth"],
        oauthScope: "okou:chat:send",
      },
      uploadVoiceRecording$,
    ),
  },
];
