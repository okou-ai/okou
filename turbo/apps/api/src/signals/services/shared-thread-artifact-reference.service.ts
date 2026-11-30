import { canReadSharedThreadPolicy$ } from "./shared-thread-access.service";
import { command } from "ccstate";
import { artifactShareReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import {
  sharedThreadArtifactPolicyKey,
  sharedThreadArtifactPolicySchema,
} from "@okouai/api-contracts/contracts/shared-thread-artifacts";
import { nowDate } from "../../lib/time";
import { env } from "../../lib/env";
import {
  generateHostedSitesPresignedGetUrl,
  artifactStorageReadError,
  readArtifactSharePolicyObject,
} from "../external/s3";
import { settle } from "../utils";
import { sharedThreadHostedSnapshotFile } from "../../lib/shared-thread-artifact";
import type { SharedThreadArtifactReference } from "./artifact-reference.service";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import { resolveArtifactDownloadUrl$ } from "./artifact-download-url.service";
import { linkLayoutFromSegment } from "@okouai/api-contracts/contracts/link-layout";
import { createHostedPreviewGrant$ } from "./private-hosted-preview.service";
import { privateArtifactsBucket } from "./private-artifact-storage.service";
import { sharedThreadArtifactsBucket } from "./shared-thread-artifact-snapshot.service";
import { checkHostedSiteAccess$ } from "./hosted-site-access.service";
import { createHostedSiteDownloadGrant$ } from "./hosted-site-download.service";

/** Snapshot authority is independent of the original resource's current state. */
export const sharedThreadArtifactSnapshot$ = command(
  async (
    { get, set },
    reference: SharedThreadArtifactReference & { readonly viewerId?: string },
    signal: AbortSignal,
  ) => {
    const stored = await settle(
      get(
        readArtifactSharePolicyObject(
          sharedThreadArtifactsBucket(),
          sharedThreadArtifactPolicyKey(
            reference.publicBrand,
            reference.threadId,
          ),
          signal,
        ),
      ),
      signal,
    );
    if (!stored.ok) {
      if (stored.error instanceof Error && stored.error.name === "NoSuchKey") {
        return null;
      }
      throw artifactStorageReadError(stored.error, "read_shared_thread_policy");
    }
    const policy = sharedThreadArtifactPolicySchema.parse(
      JSON.parse(stored.value.buffer.toString("utf8")),
    );
    if (
      policy.threadId !== reference.threadId ||
      policy.publicBrand !== reference.publicBrand ||
      policy.status !== "active" ||
      !(await set(
        canReadSharedThreadPolicy$,
        policy,
        reference.viewerId,
        signal,
      ))
    ) {
      return null;
    }
    const target = policy.resources[reference.publicToken];
    if (
      !target ||
      target.kind !== reference.target.kind ||
      target.id !== reference.target.id
    ) {
      return null;
    }
    const previewImage = policy.previews?.[reference.publicToken];
    const previewTarget = previewImage
      ? policy.resources[previewImage.token]
      : undefined;
    const previewImageUrl =
      previewImage && previewTarget?.kind === "file"
        ? new URL(
            artifactShareReferencePath(
              previewImage.reference,
              previewTarget.filename,
            ),
            env("APP_URL"),
          ).href
        : undefined;
    signal.throwIfAborted();
    return {
      target,
      previewImageUrl,
      previewTarget,
      ownerId: policy.ownerId,
      orgId: policy.orgId,
    };
  },
);

export const sharedThreadArtifactTarget$ = command(
  async (
    { set },
    reference: SharedThreadArtifactReference & { readonly viewerId?: string },
    signal: AbortSignal,
  ) => {
    const snapshot = await set(
      sharedThreadArtifactSnapshot$,
      reference,
      signal,
    );
    return snapshot?.target ?? null;
  },
);

export const resolveSharedThreadArtifactReference$ = command(
  async (
    { get, set },
    reference: SharedThreadArtifactReference & { readonly viewerId?: string },
    signal: AbortSignal,
  ) => {
    const snapshot = await set(
      sharedThreadArtifactSnapshot$,
      reference,
      signal,
    );
    signal.throwIfAborted();
    if (!snapshot) {
      return null;
    }
    const { target, previewImageUrl } = snapshot;
    if (target.kind === "file") {
      const signingDate = nowDate();
      const [preview, downloadUrl] = await Promise.all([
        set(
          resolveArtifactPreviewUrl$,
          { bucket: privateArtifactsBucket(), key: target.key, signingDate },
          signal,
        ),
        set(
          resolveArtifactDownloadUrl$,
          {
            bucket: privateArtifactsBucket(),
            key: target.key,
            filename: target.filename,
          },
          signal,
        ),
      ]);
      signal.throwIfAborted();
      return {
        ...preview,
        downloadUrl,
        filename: target.filename,
        contentType: target.contentType,
        ...(previewImageUrl ? { previewImageUrl } : {}),
        sharedThreadSnapshot: true as const,
        target: { kind: target.kind, id: target.id },
      };
    }
    if (
      !(
        await set(
          checkHostedSiteAccess$,
          { siteId: target.siteId, userId: reference.viewerId },
          signal,
        )
      ).allowed
    ) {
      return null;
    }
    const file = sharedThreadHostedSnapshotFile(target, reference.previewPath);
    if (!file) {
      return null;
    }
    const preview = await set(
      createHostedPreviewGrant$,
      {
        siteId: target.siteId,
        deploymentId: target.id,
        layout: linkLayoutFromSegment(reference.publicBrand),
        snapshotId: target.snapshotId,
      },
      signal,
    );
    const filename = file.path.slice(file.path.lastIndexOf("/") + 1);
    const prefix = `shared-artifacts/${reference.publicBrand}/${target.snapshotId}/${target.id}`;
    const grant = await set(
      createHostedSiteDownloadGrant$,
      { manifest: target.manifest, prefix, viewerId: reference.viewerId },
      signal,
    );
    const controlledUrl = grant ? new URL(grant) : null;
    controlledUrl?.searchParams.set("path", file.path);
    const downloadUrl =
      controlledUrl?.href ??
      (await get(
        generateHostedSitesPresignedGetUrl(
          sharedThreadArtifactsBucket(),
          `${prefix}${file.path}`,
          true,
          {
            signingDate: nowDate(),
            filename,
            responseCacheControl: "private, no-store",
          },
        ),
      ));
    signal.throwIfAborted();
    return {
      ...preview,
      downloadUrl,
      ...(reference.previewPath
        ? { url: new URL(reference.previewPath, preview.url).href }
        : {}),
      filename,
      contentType: file.contentType,
      ...(previewImageUrl ? { previewImageUrl } : {}),
      sharedThreadSnapshot: true as const,
      target: { kind: target.kind, id: target.id },
    };
  },
);
