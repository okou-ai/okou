import { command } from "ccstate";
import { and, eq, exists, isNull, or, sql } from "drizzle-orm";
import {
  artifacts,
  imageArtifacts,
  presentationArtifacts,
} from "@okouai/db/schema/artifact";
import {
  artifactContentEdits,
  artifactEditorVisits,
} from "@okouai/db/schema/artifact-share";
import { hostedDeployments, hostedSites } from "@okouai/db/schema/hosted-site";
import { files } from "@okouai/db/schema/file";
import type { PrepareArtifactEdit } from "@okouai/api-contracts/contracts/artifact-access";
import { MAX_ATTACHMENT_UPLOAD_BYTES } from "@okouai/core/upload-limits";
import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import {
  generatePresignedPutUrl,
  generateHostedSitesPresignedGetUrl,
  s3ObjectHead,
} from "../external/s3";
import {
  artifactEditorAccess,
  type ArtifactEditorIdentity,
} from "./artifact-editor-access";
import {
  allocatePrivateArtifact$,
  privateArtifactRecord$,
  resolvePrivateArtifactUrl$,
} from "./private-artifact-storage.service";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import {
  completeHostedSiteDeployment$,
  hostedR2Config,
  prepareHostedSiteDeployment$,
} from "./host.service";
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
    { get },
    fileId: string,
    identity: ArtifactEditorIdentity | null,
    signal: AbortSignal,
  ) => {
    const [row] = await get(db$)
      .select({ id: artifacts.id })
      .from(artifacts)
      .leftJoin(
        imageArtifacts,
        and(
          eq(artifacts.kind, "image"),
          eq(imageArtifacts.id, artifacts.entityId),
        ),
      )
      .where(
        and(
          or(
            and(eq(artifacts.kind, "file"), eq(artifacts.entityId, fileId)),
            eq(imageArtifacts.fileId, fileId),
          ),
          artifactEditorAccess(identity),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row?.id;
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

const editableTarget$ = command(
  async (
    { get, set },
    artifactId: string,
    identity: ArtifactEditorIdentity | null,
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
        sourceUrl: artifacts.sourceUrl,
        aliasUrl: artifacts.aliasUrl,
        entityId: artifacts.entityId,
        currentFileId: artifacts.currentFileId,
        imageFileId: imageArtifacts.fileId,
        siteId: presentationArtifacts.hostedSiteId,
      })
      .from(artifacts)
      .leftJoin(
        imageArtifacts,
        and(
          eq(artifacts.kind, "image"),
          eq(imageArtifacts.id, artifacts.entityId),
        ),
      )
      .leftJoin(
        presentationArtifacts,
        and(
          eq(artifacts.kind, "presentation"),
          eq(presentationArtifacts.id, artifacts.entityId),
        ),
      )
      .where(and(eq(artifacts.id, artifactId), artifactEditorAccess(identity)))
      .limit(1);
    signal.throwIfAborted();
    if (!a) {
      return null;
    }
    if (a.kind === "file" || a.kind === "image") {
      const originalId = a.kind === "file" ? a.entityId : a.imageFileId;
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
    const siteId = a.kind === "hosted-site" ? a.entityId : a.siteId;
    if (!siteId) {
      return null;
    }
    const [site] = await db
      .select({
        id: hostedSites.id,
        slug: hostedSites.slug,
        requestedSlug: hostedSites.requestedSlug,
        activeId: hostedDeployments.id,
        prefix: hostedDeployments.r2Prefix,
        manifest: hostedDeployments.manifest,
        spaFallback: hostedDeployments.spaFallback,
        url: hostedDeployments.url,
      })
      .from(hostedSites)
      .innerJoin(
        hostedDeployments,
        and(
          eq(hostedDeployments.id, hostedSites.activeDeploymentId),
          eq(hostedDeployments.siteId, hostedSites.id),
          eq(hostedDeployments.status, "ready"),
        ),
      )
      .where(
        and(
          eq(hostedSites.id, siteId),
          eq(hostedSites.orgId, a.orgId),
          eq(hostedSites.userId, a.userId),
          isNull(hostedSites.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return site
      ? { kind: "site" as const, a, site, revision: site.activeId }
      : null;
  },
);

export const getEditableArtifactContent$ = command(
  async (
    { get, set },
    artifactId: string,
    identity: ArtifactEditorIdentity | null,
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
      const entry = target.site.manifest.files["/index.html"];
      if (!entry) {
        return unavailable();
      }
      const storage = hostedR2Config();
      if (storage.status === "config_error") {
        throw new Error(storage.message);
      }
      const url = await get(
        generateHostedSitesPresignedGetUrl(
          storage.config.bucket,
          target.site.prefix + entry.path,
          true,
        ),
      );
      signal.throwIfAborted();
      return {
        status: 200 as const,
        body: {
          ...common,
          kind: "site" as const,
          filename: "index.html",
          contentType: entry.contentType,
          size: entry.size,
          url,
          viewUrl,
        },
      };
    }
    const { file } = target;
    const preview = await set(
      resolveArtifactPreviewUrl$,
      { bucket: file.bucket, key: file.key, signingDate: nowDate() },
      signal,
    );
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
        url: preview.url,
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

type SiteEditTarget = Extract<
  NonNullable<Awaited<ReturnType<(typeof editableTarget$)["write"]>>>,
  { kind: "site" }
>;
const stageSiteEdit$ = command(
  async (
    { set },
    target: SiteEditTarget,
    content: Exclude<PrepareArtifactEdit["content"], { kind: "file" }>,
    signal: AbortSignal,
  ) => {
    const manifest =
      content.kind === "site"
        ? content.files
        : Object.values(target.site.manifest.files).map((f) => {
            return f.path === "/index.html"
              ? { ...f, size: content.size, sha256: content.sha256 }
              : f;
          });
    if (
      content.kind === "site-entry" &&
      !target.site.manifest.files["/index.html"]
    ) {
      return changed();
    }
    // The client supplies only files. The published site's identity, ownership and settings are server selected.
    const prepared = await set(
      prepareHostedSiteDeployment$,
      {
        orgId: target.a.orgId,
        userId: target.a.userId,
        editSiteId: target.site.id,
        existingAssetsPrefix:
          content.kind === "site-entry" ? target.site.prefix : undefined,
        body: {
          site: target.site.requestedSlug ?? target.site.slug,
          title: target.a.title,
          spaFallback: target.site.spaFallback,
          artifactKind:
            target.a.kind === "presentation"
              ? "presentation-html"
              : "hosted-site",
          files: manifest,
        },
      },
      signal,
    );
    if (prepared.status === "bad_request") {
      return badRequestMessage(prepared.message);
    }
    if (prepared.status === "conflict") {
      return conflict(prepared.message);
    }
    if (prepared.status === "config_error") {
      throw new Error(prepared.message);
    }
    if (prepared.status !== "ok" || prepared.body.siteId !== target.site.id) {
      return unavailable();
    }
    const manifestFiles = new Map(
      manifest.map((f) => {
        return [f.path, f];
      }),
    );
    const uploads = [];
    for (const upload of prepared.body.uploads) {
      const file = manifestFiles.get(upload.path)!;
      uploads.push({
        path: upload.path,
        url: upload.uploadUrl,
        headers: immutableHeaders(file.contentType, file.sha256),
      });
    }

    const sizeBytes = manifest.reduce((sum, f) => {
      return sum + f.size;
    }, 0);
    return {
      status: 200 as const,
      targetId: prepared.body.deploymentId,
      sizeBytes,
      uploads,
    };
  },
);

export const prepareArtifactContentEdit$ = command(
  async (
    { get, set },
    artifactId: string,
    identity: ArtifactEditorIdentity | null,
    input: PrepareArtifactEdit,
    signal: AbortSignal,
  ) => {
    const target = await set(editableTarget$, artifactId, identity, signal);
    if (!target) {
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
        userId: identity?.userId ?? "anonymous",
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
    let targetId: string;
    let sizeBytes: number;
    const uploads: {
      path: string;
      url: string;
      headers: Record<string, string>;
    }[] = [];
    if (target.kind === "file" && input.content.kind === "file") {
      const { size, sha256 } = input.content;
      if (size > MAX_ATTACHMENT_UPLOAD_BYTES) {
        return badRequestMessage("File is too large");
      }
      const { file } = target;
      const staged = await set(
        allocatePrivateArtifact$,
        {
          orgId: file.orgId,
          userId: file.userId,
          filename: file.filename,
          contentType: file.contentType,
          size,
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
            usePublicEndpoint: true,
            contentLength: size,
            immutableChecksum: headers["x-amz-checksum-sha256"],
          },
          signal,
        ),
      );
      signal.throwIfAborted();
      uploads.push({ path: "/", url, headers });
      targetId = staged.id;
      sizeBytes = size;
    } else if (target.kind === "site" && input.content.kind !== "file") {
      const staged = await set(stageSiteEdit$, target, input.content, signal);
      if (staged.status !== 200) {
        return staged;
      }
      targetId = staged.targetId;
      sizeBytes = staged.sizeBytes;
      uploads.push(...staged.uploads);
    } else {
      return badRequestMessage(
        "The replacement must match the artifact's storage type",
      );
    }
    const [edit] = await set(writeDb$)
      .insert(artifactContentEdits)
      .values({
        artifactId,
        baseRevision: target.revision,
        editorUserId: identity?.userId ?? null,
        targetId,
        sizeBytes,
        checksum: input.content.kind === "file" ? input.content.sha256 : null,
      })
      .returning({ id: artifactContentEdits.id });
    signal.throwIfAborted();
    return { status: 200 as const, body: { editId: edit!.id, uploads } };
  },
);

const commitSiteEdit$ = command(
  async (
    { set },
    target: SiteEditTarget,
    edit: typeof artifactContentEdits.$inferSelect,
    identity: ArtifactEditorIdentity | null,
    signal: AbortSignal,
  ) => {
    const { id: editId, artifactId } = edit;
    const result = await set(
      completeHostedSiteDeployment$,
      {
        orgId: target.a.orgId,
        userId: target.a.userId,
        deploymentId: edit.targetId,
        edit: {
          editId,
          artifactId,
          baseRevision: edit.baseRevision,
          editor: identity,
        },
      },
      signal,
    );
    if (result.status === "conflict") {
      return changed();
    }
    if (result.status === "bad_request") {
      return badRequestMessage(result.message);
    }
    if (result.status === "config_error") {
      throw new Error(result.message);
    }
    if (result.status !== "ok") {
      return unavailable();
    }
    return { status: 200 as const, body: { revision: edit.targetId } };
  },
);

export const commitArtifactContentEdit$ = command(
  async (
    { get, set },
    artifactId: string,
    editId: string,
    identity: ArtifactEditorIdentity | null,
    signal: AbortSignal,
  ) => {
    const target = await set(editableTarget$, artifactId, identity, signal);
    if (!target) {
      return unavailable();
    }
    const db = set(writeDb$);
    const editKey = and(
      eq(artifactContentEdits.id, editId),
      eq(artifactContentEdits.artifactId, artifactId),
      identity
        ? eq(artifactContentEdits.editorUserId, identity.userId)
        : isNull(artifactContentEdits.editorUserId),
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
    if (target.kind === "site") {
      return set(commitSiteEdit$, target, edit, identity, signal);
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
    const head = await get(
      s3ObjectHead(staged.bucket, staged.key, undefined, signal),
    );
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
          thumbnail:
            target.file.contentType.startsWith("image/") && target.a.sourceUrl
              ? { url: target.a.sourceUrl }
              : null,
        })
        .where(
          and(
            eq(artifacts.id, artifactId),
            artifactEditorAccess(identity),
            sql`coalesce(${artifacts.currentFileId}, ${target.originalId}::uuid) = ${edit.baseRevision}::uuid`,
          ),
        )
        .returning({ id: artifacts.id }),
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
    const [saved] = await db
      .with(published, completed)
      .update(artifactContentEdits)
      .set({ committedAt: nowDate() })
      .where(and(editKey, exists(db.select().from(completed))))
      .returning({ id: artifactContentEdits.id });
    signal.throwIfAborted();
    if (saved) {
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
