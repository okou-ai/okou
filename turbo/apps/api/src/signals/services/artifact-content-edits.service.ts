import { artifactMutation, imageCover } from "./artifact-mutation";
import { notifyArtifactCatalogChanged$ } from "./artifact-catalog.service";
import { command } from "ccstate";
import { and, eq, exists, isNull, sql } from "drizzle-orm";
import { artifacts } from "@okouai/db/schema/artifact";
import {
  artifactContentEdits,
  artifactEditorVisits,
} from "@okouai/db/schema/artifact-share";
import { hostedDeployments, hostedSites } from "@okouai/db/schema/hosted-site";
import { files } from "@okouai/db/schema/file";
import type { PrepareArtifactEdit } from "@okouai/api-contracts/contracts/artifact-access";
import {
  MAX_SINGLE_PUT_UPLOAD_BYTES,
  MAX_SINGLE_PUT_UPLOAD_LABEL,
} from "@okouai/core/upload-limits";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { publishVideoUpload } from "../external/video-poster";
import { generatePresignedPutUrl, s3ObjectHead } from "../external/s3";
import {
  artifactEditorAccess,
  canEditArtifact$,
  type ArtifactEditorIdentity,
} from "./artifact-editor-access";
import {
  findActiveArtifactByFileId$,
  resolveCatalogFileId$,
  resolveCatalogSiteId$,
} from "./artifact-file-share-access.service";
import {
  allocatePrivateArtifact$,
  privateArtifactRecord$,
  resolvePrivateArtifactUrl$,
} from "./private-artifact-storage.service";
import {
  appDownloadPaywalled$,
  artifactPaywallRequired,
} from "./artifact-paywall.service";
import { resolveArtifactDownloadUrl$ } from "./artifact-download-url.service";
import { consumeHostedSiteSharingQuota$ } from "./hosted-site-sharing-quota.service";
import { rejectSuspendedOrg$ } from "./org-suspension.service";

const unavailable = () => {
  return notFound("Artifact editing is unavailable");
};
const changed = () => {
  return conflict(
    "The artifact or its editing permissions changed. Reload before saving.",
  );
};

export const editableFileArtifactId$ = command(
  async (
    { set },
    fileId: string,
    identity: ArtifactEditorIdentity,
    signal: AbortSignal,
  ) => {
    const artifact = await set(findActiveArtifactByFileId$, fileId, signal);
    if (!artifact) {
      return undefined;
    }
    const editable = await set(canEditArtifact$, artifact, identity, signal);
    return editable ? artifact.id : undefined;
  },
);

export const recordArtifactEditorVisit$ = command(
  async (
    { set },
    artifactId: string,
    identity: ArtifactEditorIdentity,
    signal: AbortSignal,
  ) => {
    if (!identity.orgId) {
      return;
    }
    const db = set(writeDb$);
    await db
      .insert(artifactEditorVisits)
      .select(
        db
          .select({
            userId: sql`${identity.userId}::text`
              .mapWith(artifactEditorVisits.userId)
              .as("user_id"),
            orgId: sql`${identity.orgId}::text`
              .mapWith(artifactEditorVisits.orgId)
              .as("org_id"),
            artifactId: artifacts.id,
          })
          .from(artifacts)
          .where(
            and(
              eq(artifacts.id, artifactId),
              eq(artifacts.visibility, "public"),
              eq(artifacts.publicRole, "editor"),
              artifactEditorAccess(identity),
            ),
          ),
      )
      .onConflictDoNothing();
    signal.throwIfAborted();
  },
);

const resolveEditableSite$ = command(
  async (
    { get, set },
    args: {
      readonly kind: "hosted-site" | "presentation";
      readonly entityId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const siteId = await set(
      resolveCatalogSiteId$,
      args.kind,
      args.entityId,
      signal,
    );
    if (!siteId) {
      return null;
    }
    const db = get(db$);
    const [hostedSite] = await db
      .select({
        id: hostedSites.id,
        publicSlug: hostedSites.publicSlug,
        activeDeploymentId: hostedSites.activeDeploymentId,
      })
      .from(hostedSites)
      .where(
        and(
          eq(hostedSites.id, siteId),
          eq(hostedSites.orgId, args.orgId),
          eq(hostedSites.userId, args.userId),
          isNull(hostedSites.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!hostedSite?.activeDeploymentId) {
      return null;
    }
    const [deployment] = await db
      .select({
        id: hostedDeployments.id,
        url: hostedDeployments.url,
      })
      .from(hostedDeployments)
      .where(
        and(
          eq(hostedDeployments.id, hostedSite.activeDeploymentId),
          eq(hostedDeployments.siteId, hostedSite.id),
          eq(hostedDeployments.status, "ready"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return deployment
      ? {
          id: hostedSite.id,
          publicSlug: hostedSite.publicSlug,
          activeId: deployment.id,
          url: deployment.url,
        }
      : null;
  },
);

const editableTarget$ = command(
  async (
    { get, set },
    artifactId: string,
    identity: ArtifactEditorIdentity,
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const [a] = await db
      .select({
        id: artifacts.id,
        kind: artifacts.kind,
        title: artifacts.title,
        userId: artifacts.authorUserId,
        orgId: artifacts.orgId,
        logicalKey: artifacts.logicalKey,
        visibility: artifacts.visibility,
        organizationRole: artifacts.organizationRole,
        publicRole: artifacts.publicRole,
        deletedAt: artifacts.deletedAt,
        chatThreadId: artifacts.chatThreadId,
        sourceUrl: artifacts.sourceUrl,
        aliasUrl: artifacts.aliasUrl,
        entityId: artifacts.entityId,
        currentFileId: artifacts.currentFileId,
      })
      .from(artifacts)
      .where(eq(artifacts.id, artifactId))
      .limit(1);
    signal.throwIfAborted();
    if (!a) {
      return null;
    }
    const editable = await set(
      canEditArtifact$,
      { ...a, authorUserId: a.userId },
      identity,
      signal,
    );
    if (!editable) {
      return null;
    }
    if (a.kind === "file" || a.kind === "image") {
      const originalId = await set(
        resolveCatalogFileId$,
        a.kind,
        a.entityId,
        signal,
      );
      if (!originalId) {
        return null;
      }
      const file = await set(
        privateArtifactRecord$,
        a.currentFileId ?? originalId,
        signal,
      );
      if (
        !file?.isReady ||
        file.orgId !== a.orgId ||
        file.userId !== a.userId
      ) {
        return null;
      }
      return { kind: "file" as const, a, file, originalId, revision: file.id };
    }
    const site = await set(
      resolveEditableSite$,
      { ...a, kind: a.kind },
      signal,
    );
    return site
      ? { kind: "site" as const, a, site, revision: site.activeId }
      : null;
  },
);

export const getEditableArtifactContent$ = command(
  async (
    { set },
    artifactId: string,
    identity: ArtifactEditorIdentity,
    source: "download" | undefined,
    signal: AbortSignal,
  ) => {
    const target = await set(editableTarget$, artifactId, identity, signal);
    if (!target) {
      return unavailable();
    }
    const common = {
      artifactId,
      title: target.a.title,
      revision: target.revision,
    };
    if (target.kind === "site") {
      const viewUrl = target.a.aliasUrl ?? target.site.url;
      return {
        status: 200 as const,
        body: {
          ...common,
          kind: "site" as const,
          publicSlug: target.site.publicSlug,
          viewUrl,
        },
      };
    }
    const { file } = target;
    if (source && (await set(appDownloadPaywalled$, signal))) {
      return artifactPaywallRequired("Downloading artifacts");
    }
    const viewUrl =
      target.a.sourceUrl ??
      (await set(
        resolvePrivateArtifactUrl$,
        { id: target.originalId, filename: file.filename },
        signal,
      ));
    return {
      status: 200 as const,
      body: {
        ...common,
        kind: "file" as const,
        filename: file.filename,
        contentType: file.contentType,
        size: file.sizeBytes ?? undefined,
        ...(source
          ? {
              downloadUrl: await set(resolveArtifactDownloadUrl$, file, signal),
            }
          : {}),
        viewUrl,
      },
    };
  },
);

function immutableHeaders(contentType: string, sha256: string) {
  return {
    "content-type": contentType,
    "if-none-match": "*",
    "x-amz-checksum-sha256": Buffer.from(sha256, "hex").toString("base64"),
  };
}

export const prepareArtifactContentEdit$ = command(
  async (
    { get, set },
    artifactId: string,
    identity: ArtifactEditorIdentity,
    input: PrepareArtifactEdit,
    signal: AbortSignal,
  ) => {
    const target = await set(editableTarget$, artifactId, identity, signal);
    if (target?.kind !== "file") {
      return unavailable();
    }
    if (target.revision !== input.baseRevision) {
      return changed();
    }
    const suspended = await set(rejectSuspendedOrg$, target.a.orgId, signal);
    if (suspended) {
      return suspended;
    }
    const retryAfter = await set(
      consumeHostedSiteSharingQuota$,
      {
        kind: "content-edit",
        orgId: target.a.orgId,
        userId: identity.userId,
        artifactId,
      },
      signal,
    );
    if (retryAfter) {
      return {
        status: 429 as const,
        body: {
          error: {
            code: "RATE_LIMIT_EXCEEDED",
            message: "Too many uploads. Try again later.",
          },
        },
      };
    }
    const { size, sha256 } = input.content;
    if (size > MAX_SINGLE_PUT_UPLOAD_BYTES) {
      return badRequestMessage(
        `File is too large (max ${MAX_SINGLE_PUT_UPLOAD_LABEL})`,
      );
    }
    await set(recordArtifactEditorVisit$, artifactId, identity, signal);
    const { file } = target;
    const staged = await set(
      allocatePrivateArtifact$,
      {
        orgId: file.orgId,
        userId: file.userId,
        filename: file.filename,
        contentType: file.contentType,
        checksumSha256: sha256,
      },
      signal,
    );
    const headers = immutableHeaders(file.contentType, sha256);
    const url = await get(
      generatePresignedPutUrl(
        staged.bucket,
        staged.key,
        file.contentType,
        {
          contentLength: size,
          immutableChecksum: headers["x-amz-checksum-sha256"],
        },
        signal,
      ),
    );
    signal.throwIfAborted();
    const [edit] = await set(writeDb$)
      .insert(artifactContentEdits)
      .values({
        artifactId,
        baseRevision: target.revision,
        editorUserId: identity.userId,
        targetId: staged.id,
        sizeBytes: size,
        checksum: sha256,
      })
      .returning({ id: artifactContentEdits.id });
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: { editId: edit!.id, uploads: [{ path: "/", url, headers }] },
    };
  },
);

export const commitArtifactContentEdit$ = command(
  async (
    { get, set },
    artifactId: string,
    editId: string,
    identity: ArtifactEditorIdentity,
    signal: AbortSignal,
  ) => {
    const target = await set(editableTarget$, artifactId, identity, signal);
    if (target?.kind !== "file") {
      return unavailable();
    }
    const db = set(writeDb$);
    const editKey = and(
      eq(artifactContentEdits.id, editId),
      eq(artifactContentEdits.artifactId, artifactId),
      eq(artifactContentEdits.editorUserId, identity.userId),
    );
    const [edit] = await db
      .select()
      .from(artifactContentEdits)
      .where(editKey)
      .limit(1);
    signal.throwIfAborted();
    if (!edit) {
      return unavailable();
    }
    const success = { status: 200 as const, body: { revision: edit.targetId } };
    if (edit.committedAt) {
      return success;
    }
    if (![edit.baseRevision, edit.targetId].includes(target.revision)) {
      return changed();
    }
    const suspended = await set(rejectSuspendedOrg$, target.a.orgId, signal);
    if (suspended) {
      return suspended;
    }
    const staged = await set(privateArtifactRecord$, edit.targetId, signal);
    if (
      !staged ||
      staged.checksumSha256 !== edit.checksum ||
      staged.userId !== target.a.userId ||
      staged.orgId !== target.a.orgId
    ) {
      return unavailable();
    }
    const head = await get(s3ObjectHead(staged.bucket, staged.key, signal));
    signal.throwIfAborted();
    if (
      head.kind === "missing" ||
      head.contentLength !== edit.sizeBytes ||
      head.contentType !== staged.contentType
    ) {
      return badRequestMessage("Upload the complete replacement before saving");
    }
    // One conditional statement publishes the file, completes its metadata and records the receipt.
    const published = db.$with("published_edit").as(
      db
        .update(artifacts)
        .set({
          currentFileId: staged.id,
          updatedAt: nowDate(),
          thumbnail: staged.contentType.startsWith("image/")
            ? imageCover(staged.id, staged.filename)
            : null,
        })
        .where(
          and(
            eq(artifacts.id, artifactId),
            artifactEditorAccess(identity),
            sql`coalesce(${artifacts.currentFileId}, ${target.originalId}::uuid) = ${edit.baseRevision}::uuid`,
          ),
        )
        .returning({
          id: artifacts.id,
          streamSeq: artifactMutation().as("stream_seq"),
        }),
    );
    const completed = db.$with("completed_edit_file").as(
      db
        .update(files)
        .set({ sizeBytes: edit.sizeBytes })
        .where(
          and(eq(files.id, staged.id), exists(db.select().from(published))),
        )
        .returning({ id: files.id }),
    );
    const saved = await db
      .with(published, completed)
      .update(artifactContentEdits)
      .set({ committedAt: nowDate() })
      .where(and(editKey, exists(db.select().from(completed))));
    signal.throwIfAborted();
    if (saved.rowCount) {
      publishVideoUpload(staged.id, staged.contentType, edit.sizeBytes);
      await set(notifyArtifactCatalogChanged$, {
        id: artifactId,
        orgId: target.a.orgId,
        authorUserId: target.a.userId,
        chatThreadId: target.a.chatThreadId,
      });
      signal.throwIfAborted();
      return success;
    }
    const [receipt] = await db
      .select({ committedAt: artifactContentEdits.committedAt })
      .from(artifactContentEdits)
      .where(editKey);
    signal.throwIfAborted();
    return receipt?.committedAt ? success : changed();
  },
);
