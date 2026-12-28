import { GMAIL_RUN_FILE_PREFIX } from "@okouai/api-contracts/validators/gmail-attachments";
import { attachmentRedirect, resumeAttachment } from "./attachment-redirect";
import { gmailRunDownload$ } from "../services/gmail-run-attachment.service";
import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { webFilesContract } from "@okouai/api-contracts/contracts/web-files";

import { notFound } from "../../lib/error";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import { resolveArtifactPreviewUrl$ } from "../services/artifact-preview-url.service";
import { resolveArtifactDownloadUrl$ } from "../services/artifact-download-url.service";
import {
  uploadedArtifactObject$,
  uploadedArtifactPreviewImageUrl$,
} from "../services/uploaded-artifact.service";
import type { RouteEntry } from "../route-entry";

const fileUrlInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  const params = get(queryOf(webFilesContract.fileUrl));

  if (params.file_id.startsWith(GMAIL_RUN_FILE_PREFIX)) {
    if (auth.tokenType !== "agent") {
      return notFound("File not found");
    }
    const grant = await set(gmailRunDownload$, auth, params.file_id, signal);
    if (!grant) {
      return notFound("File not found");
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    return { status: 200 as const, body: grant };
  }
  const identity = {
    userId: auth.userId,
    orgId: auth.orgId,
    id: params.file_id,
  };
  const object = await set(
    uploadedArtifactObject$,
    { ...identity, resolvePrivateUrl: false },
    signal,
  );
  signal.throwIfAborted();
  if (!object) {
    return notFound("File not found");
  }
  const previewImageUrl = await set(
    uploadedArtifactPreviewImageUrl$,
    { ...identity, revisionId: identity.id, contentType: object.contentType },
    signal,
  );

  // Signed against the object key resolved for this user, so the URL never
  // widens beyond what the ownership check already allowed.
  const preview = await set(
    resolveArtifactPreviewUrl$,
    { bucket: object.bucket, key: object.key, signingDate: nowDate() },
    signal,
  );
  const downloadUrl = await set(resolveArtifactDownloadUrl$, object, signal);

  signal.throwIfAborted();
  set(setResHeader$, "Cache-Control", "private, no-store");
  return {
    status: 200 as const,
    body: {
      ...preview,
      downloadUrl,
      publicUrl: object.isPrivate ? null : object.url,
      previewImageUrl,
      ...("voiceDurationSeconds" in object &&
      object.voiceDurationSeconds !== undefined
        ? { voiceDurationSeconds: object.voiceDurationSeconds }
        : {}),
    },
  };
});

const fileAuth = {
  requireOrganization: false,
  missingOrganizationStatus: 401,
  agentAccess: true,
} as const;

const download$ = authRoute(
  fileAuth,
  command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(authContext$);
    const { file_id: fileId } = get(queryOf(webFilesContract.attachment));
    const file = await set(
      uploadedArtifactObject$,
      {
        userId: auth.userId,
        orgId: auth.orgId,
        id: fileId,
        resolvePrivateUrl: false,
      },
      signal,
    );
    if (!file) {
      return notFound("File not found");
    }
    const url = await set(resolveArtifactDownloadUrl$, file, signal);
    signal.throwIfAborted();
    return attachmentRedirect(url);
  }),
);

export const webFileUrlRoutes: readonly RouteEntry[] = [
  {
    route: webFilesContract.attachment,
    handler: command(async ({ get, set }, signal: AbortSignal) => {
      const result = await set(download$, signal);
      if (result.status === 401) {
        return resumeAttachment(
          "upload",
          get(queryOf(webFilesContract.attachment)).file_id,
        );
      }
      return result;
    }),
  },
  {
    route: webFilesContract.fileUrl,
    handler: authRoute(fileAuth, fileUrlInner$),
  },
];
