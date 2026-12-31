import { bestEffort } from "../utils";
import { command } from "ccstate";
import type { LinkLayout } from "@okouai/api-contracts/contracts/link-layout";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";

import { badRequestMessage } from "../../lib/error";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setArtifactUploadLog$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import {
  isDeviceVoiceUpload,
  normalizeWebUploadContentType,
} from "../../lib/uploads-constants";
import { files } from "@okouai/db/schema/file";
import { writeDb$ } from "../external/db";
import { uploadedArtifactObject$ } from "../services/uploaded-artifact.service";
import { registerLegacyArtifactFile$ } from "../services/artifact-delivery.service";
import { completePrivateArtifact$ } from "../services/private-artifact-storage.service";
import { publishVideoUpload } from "../external/video-poster";
import { upsertFileArtifact$ } from "../services/artifact-catalog.service";
import { rejectSuspendedOrg$ } from "../services/org-suspension.service";
import type { RouteEntry } from "../route-entry";

const completeBody$ = bodyResultOf(uploadsContract.complete);

const completePublicFile$ = command(
  async (
    { set },
    file: {
      readonly id: string;
      readonly orgId: string | null | undefined;
      readonly userId: string;
      readonly runId: string | undefined;
      readonly chatThreadId: string | null | undefined;
      readonly filename: string;
      readonly title?: string;
      readonly contentType: string;
      readonly layout: LinkLayout;
      readonly key: string;
      readonly url: string;
      readonly size: number;
    },
    signal: AbortSignal,
  ) => {
    const {
      id,
      orgId,
      userId,
      runId,
      chatThreadId,
      filename,
      contentType,
      layout,
      key,
      url,
      size,
    } = file;
    await set(
      registerLegacyArtifactFile$,
      { key, filename, contentType, layout },
      signal,
    );
    if (!orgId) {
      return;
    }

    const [stored] = await set(writeDb$)
      .insert(files)
      .values({
        id,
        orgId,
        ownerUserId: userId,
        storageKey: key,
        filename,
        contentType,
        sizeBytes: size,
        origin: runId ? "agent" : "user",
      })
      .onConflictDoUpdate({
        target: files.id,
        set: { contentType, sizeBytes: size },
      })
      .returning({ origin: files.origin });
    signal.throwIfAborted();
    let createdArtifactId: string | undefined;
    if (runId) {
      createdArtifactId = await set(
        upsertFileArtifact$,
        {
          fileId: id,
          orgId,
          userId,
          filename,
          title: file.title,
          contentType,
          sourceUrl: url,
          runId,
          chatThreadId,
        },
        signal,
      );
    }
    publishVideoUpload(id, contentType, size);
    return stored?.origin === "agent" ? createdArtifactId : undefined;
  },
);

const completeInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(authContext$);
  const body = await get(completeBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return {
      status: 400 as const,
      body: {
        error: { message: "Invalid request body", code: "BAD_REQUEST" },
      },
    };
  }

  const { id, contentType: requestedContentType } = body.data;

  if (auth.orgId) {
    const suspended = await set(rejectSuspendedOrg$, auth.orgId, signal);
    if (suspended) {
      return suspended;
    }
  }

  const s3Object = await set(
    uploadedArtifactObject$,
    { userId: auth.userId, orgId: auth.orgId, id },
    signal,
  );
  signal.throwIfAborted();
  if (!s3Object) {
    return {
      status: 404 as const,
      body: {
        error: { message: "Uploaded file not found", code: "NOT_FOUND" },
      },
    };
  }

  if (
    auth.tokenType === "oauth" &&
    (!s3Object.isPrivate ||
      !isDeviceVoiceUpload(s3Object.contentType, s3Object.size))
  ) {
    return badRequestMessage(
      "Expected a private WAV or FLAC recording up to 25 MiB",
    );
  }

  const filename = s3Object.filename;
  const contentType =
    !s3Object.isPrivate && requestedContentType
      ? normalizeWebUploadContentType(requestedContentType)
      : s3Object.contentType;
  const size = s3Object.size;
  const url = s3Object.url;
  const runId = "runId" in auth ? auth.runId : undefined;
  const chatThreadId =
    "chatThreadId" in auth ? (auth.chatThreadId ?? undefined) : undefined;

  const createdArtifactId = s3Object.isPrivate
    ? await set(
        completePrivateArtifact$,
        {
          id,
          url,
          contentType,
          size,
          runId,
          chatThreadId,
          title: body.data.title,
        },
        signal,
      )
    : await set(
        completePublicFile$,
        {
          ...s3Object,
          title: body.data.title,
          id,
          contentType,
          runId,
          chatThreadId,
          orgId: auth.orgId,
          userId: auth.userId,
        },
        signal,
      );
  signal.throwIfAborted();
  if (createdArtifactId) {
    await bestEffort(
      set(
        setArtifactUploadLog$,
        auth,
        createdArtifactId,
        { filename, contentType },
        signal,
      ),
    );
  }

  return {
    status: 200 as const,
    body: { id, filename, contentType, size, url },
  };
});

export const uploadsCompleteRoutes: readonly RouteEntry[] = [
  {
    route: uploadsContract.complete,
    handler: authRoute(
      { agentAccess: true, oauthScope: "okou:chat:send" },
      completeInner$,
    ),
  },
];
