import { command } from "ccstate";
import type { LinkLayout } from "@okouai/api-contracts/contracts/link-layout";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";

import { badRequestMessage } from "../../lib/error";
import { MAX_TOTAL_AUDIO_BYTES } from "@okouai/api-contracts/contracts/voice-clips";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { normalizeWebUploadContentType } from "../../lib/uploads-constants";
import { files } from "@okouai/db/schema/file";
import { writeDb$ } from "../external/db";
import { uploadedArtifactObject$ } from "../services/uploaded-artifact.service";
import { registerLegacyArtifactFile$ } from "../services/artifact-delivery.service";
import { completePrivateArtifact$ } from "../services/private-artifact-storage.service";
import { upsertFileArtifact$ } from "../services/artifact-catalog.service";
import { recordPresentationDelivery$ } from "../services/presentation-delivery.service";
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
      readonly filename: string;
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

    await set(writeDb$)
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
      });
    signal.throwIfAborted();
    if (runId) {
      await set(
        upsertFileArtifact$,
        {
          fileId: id,
          orgId,
          userId,
          filename,
          contentType,
          sourceUrl: url,
          runId,
        },
        signal,
      );
    }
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
      s3Object.contentType !== "audio/wav" ||
      s3Object.size <= 44 ||
      s3Object.size > MAX_TOTAL_AUDIO_BYTES)
  ) {
    return badRequestMessage("Expected a private WAV recording up to 25 MiB");
  }

  const filename = s3Object.filename;
  const contentType =
    !s3Object.isPrivate && requestedContentType
      ? normalizeWebUploadContentType(requestedContentType)
      : s3Object.contentType;
  const size = s3Object.size;
  const url = s3Object.url;
  const runId = "runId" in auth ? auth.runId : undefined;

  if (s3Object.isPrivate) {
    await set(
      completePrivateArtifact$,
      { id, url, contentType, size, runId },
      signal,
    );
  } else {
    await set(
      completePublicFile$,
      {
        ...s3Object,
        id,
        contentType,
        runId,
        orgId: auth.orgId,
        userId: auth.userId,
      },
      signal,
    );
  }
  signal.throwIfAborted();
  const output = body.data.presentationOutput;
  if (
    output &&
    runId &&
    auth.orgId &&
    !(await set(
      recordPresentationDelivery$,
      {
        ...s3Object,
        output,
        runId,
        userId: auth.userId,
        orgId: auth.orgId,
        fileId: id,
        contentType,
      },
      signal,
    ))
  ) {
    return badRequestMessage(
      "Expected a PowerPoint delivery or a result tied to an available PowerPoint in this chat",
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
      { requiredCapability: "file:write", oauthScope: "okou:chat:send" },
      completeInner$,
    ),
  },
];
