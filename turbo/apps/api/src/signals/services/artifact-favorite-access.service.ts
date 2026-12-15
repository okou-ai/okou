import {
  fileOrImageArtifactPredicate,
  resolveInvitedArtifactFile$,
} from "./artifact-file-share-access.service";
import { command } from "ccstate";
import { and, desc, eq, inArray, isNull, or } from "drizzle-orm";
import { uuid } from "zod";
import type { ArtifactCatalogCategory } from "@okouai/api-contracts/contracts/artifact-catalog";
import { isArtifactDeliveryFilePath } from "@okouai/api-contracts/contracts/artifact-delivery";
import type { ArtifactFavoriteDetail } from "@okouai/api-contracts/contracts/artifact-favorites";
import { linkLayoutFromSegment } from "@okouai/api-contracts/contracts/link-layout";
import { artifacts, imageArtifacts } from "@okouai/db/schema/artifact";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { files } from "@okouai/db/schema/file";
import { sharedThreads } from "@okouai/db/schema/shared-thread";
import {
  hostedDeployments,
  hostedSites,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";
import { env } from "../../lib/env";
import {
  buildFileUrlFromKey,
  canonicalOkouArtifactCatalogUrl,
} from "../../lib/file-url";
import { inferMimetype } from "../../lib/mimetype";
import { nowDate } from "../../lib/time";
import {
  isSharedThreadArtifactLogicalKey,
  sharedThreadArtifactAuthorUserId,
  sharedThreadArtifactLogicalKey,
} from "../../lib/shared-thread-artifact";
import { db$ } from "../external/db";
import { s3ObjectHead } from "../external/s3";
import {
  ownedChatThreadJoin,
  toArtifactSummary,
} from "./artifact-catalog.service";
import { readArtifactDeliveryRecord$ } from "./artifact-delivery.service";
import { artifactReferenceRecord$ } from "./artifact-reference.service";
import { publicArtifactKeyFromUrl } from "./artifact-storage.service";
import { messageArtifactAddress } from "./message-artifact.service";
import {
  privateArtifactFromRow,
  resolveFileUrl$,
  type PrivateArtifactRecord,
} from "./private-artifact-storage.service";
import {
  resolveArtifactTargetShare$,
  resolvePublicArtifactUrl$,
} from "./artifact-shares.service";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import { uploadedArtifactPreviewImageUrl$ } from "./uploaded-artifact.service";
import { sharedThreadArtifactsReadable$ } from "./shared-thread-artifacts.service";
import { getHostedSiteFiles$ } from "./host.service";
import { readHostedSitePolicy$ } from "./hosted-site-access.service";
import { createHostedSitePreviewGrant$ } from "./private-hosted-preview.service";
import { probeLegacyArtifactSharePolicy$ } from "./artifact-share-probe.service";
import { siteArtifactIdentityPredicate } from "./hosted-site-artifact.service";

interface Viewer {
  readonly userId: string;
  readonly orgId: string;
}

interface CatalogTarget {
  readonly artifact: typeof artifacts.$inferSelect;
  readonly sourceChatThreadId: string | null;
}

interface TargetRead extends Viewer {
  readonly target: CatalogTarget;
}

interface ReadableFavorite {
  readonly detail: ArtifactFavoriteDetail;
  readonly category: ArtifactCatalogCategory;
}

function ownerArtifactSummary(target: CatalogTarget, isOwner: boolean) {
  return {
    ...toArtifactSummary(target.artifact),
    ...(isOwner && target.sourceChatThreadId
      ? { sourceChatThreadId: target.sourceChatThreadId }
      : {}),
  };
}

function viewerDetail(detail: ArtifactFavoriteDetail): ArtifactFavoriteDetail {
  if (detail.isOwner) {
    return detail;
  }
  const common = {
    id: detail.id,
    title: detail.title,
    thumbnail: detail.thumbnail ? { url: detail.thumbnail.url } : null,
    sourceUrl: detail.sourceUrl,
    createdAt: detail.createdAt,
    updatedAt: detail.updatedAt,
    isOwner: false,
  };
  if ("file" in detail) {
    const file = {
      id: detail.file.id,
      filename: detail.file.filename,
      contentType: detail.file.contentType,
      size: detail.file.size,
      url: detail.file.url,
      previewImageUrl: detail.file.previewImageUrl,
    };
    switch (detail.kind) {
      case "file": {
        return { ...common, kind: detail.kind, file };
      }
      case "image": {
        return {
          ...common,
          kind: detail.kind,
          file,
          model: detail.model,
          provider: detail.provider,
        };
      }
      case "avatar": {
        return {
          ...common,
          kind: detail.kind,
          file,
          model: detail.model,
          durationSeconds: detail.durationSeconds,
        };
      }
    }
  }
  if ("site" in detail) {
    return {
      ...common,
      kind: detail.kind,
      site: {
        id: detail.site.id,
        slug: detail.site.slug,
        publicSlug: detail.site.publicSlug,
        url: detail.site.url,
        deploymentVersion: detail.site.deploymentVersion,
        entrypoint: detail.site.entrypoint,
        spaFallback: detail.site.spaFallback,
      },
    };
  }
  return {
    ...common,
    kind: detail.kind,
    sharedThreadId: detail.sharedThreadId,
    sharedThread: { id: detail.sharedThread.id },
  };
}

const readSharedThreadFavorite$ = command(
  async (
    { get, set },
    args: TargetRead,
    signal: AbortSignal,
  ): Promise<ReadableFavorite | null> => {
    const catalog = args.target.artifact;
    const [thread] = await get(db$)
      .select()
      .from(sharedThreads)
      .where(
        and(
          eq(sharedThreads.id, catalog.entityId),
          eq(sharedThreads.orgId, catalog.orgId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (
      !thread ||
      thread.orgId === null ||
      thread.orgId !== catalog.orgId ||
      catalog.authorUserId !==
        sharedThreadArtifactAuthorUserId(thread.userId) ||
      !(await set(sharedThreadArtifactsReadable$, thread, args.userId, signal))
    ) {
      return null;
    }
    const isOwner =
      thread.userId === args.userId && thread.orgId === args.orgId;
    return {
      detail: viewerDetail({
        ...ownerArtifactSummary(args.target, isOwner),
        kind: "shared-thread",
        sharedThreadId: catalog.entityId,
        sharedThread: { id: catalog.entityId },
        isOwner,
      }),
      category: catalog.category ?? "other",
    };
  },
);

const favoriteSiteDeployment$ = command(
  async (
    { get, set },
    args: {
      readonly siteId: string;
      readonly owner: Viewer;
    },
    signal: AbortSignal,
  ) => {
    const policy = await set(readHostedSitePolicy$, args.siteId, signal);
    if (
      !policy ||
      policy.site.userId !== args.owner.userId ||
      policy.site.orgId !== args.owner.orgId
    ) {
      return null;
    }
    // Match the canonical catalog: the active Site publication, or the latest
    // ready historical owner-private deployment when no publication is active.
    const deploymentId = policy.site.activeDeploymentId;
    const [deployment] = deploymentId
      ? await get(db$)
          .select()
          .from(hostedDeployments)
          .where(
            and(
              eq(hostedDeployments.id, deploymentId),
              eq(hostedDeployments.siteId, args.siteId),
              eq(hostedDeployments.userId, args.owner.userId),
              eq(hostedDeployments.orgId, args.owner.orgId),
            ),
          )
          .limit(1)
      : await get(db$)
          .select()
          .from(privateHostedDeployments)
          .where(
            and(
              eq(privateHostedDeployments.siteId, args.siteId),
              eq(privateHostedDeployments.userId, args.owner.userId),
              eq(privateHostedDeployments.orgId, args.owner.orgId),
              eq(privateHostedDeployments.status, "ready"),
            ),
          )
          .orderBy(desc(privateHostedDeployments.createdAt))
          .limit(1);
    signal.throwIfAborted();
    return deployment?.status === "ready" ? { deployment, policy } : null;
  },
);

const readSiteFavorite$ = command(
  async (
    { set },
    args: TargetRead,
    signal: AbortSignal,
  ): Promise<ReadableFavorite | null> => {
    const catalog = args.target.artifact;
    const owner = { orgId: catalog.orgId, userId: catalog.authorUserId };
    const isOwner = owner.userId === args.userId && owner.orgId === args.orgId;
    const siteId = uuid().parse(catalog.logicalKey.slice("site:".length));
    const current = await set(
      favoriteSiteDeployment$,
      { siteId, owner },
      signal,
    );
    if (!current) {
      return null;
    }
    const { deployment, policy } = current;
    const deploymentId = deployment.id;
    if (!isOwner) {
      // The production files authority checks exact-version grants as well as
      // current visibility and direct/channel recipients. An old HTML share
      // cannot authorize a newer owner-private deployment of the same Site.
      const access = await set(
        getHostedSiteFiles$,
        {
          publicSlug: `dpl-${deploymentId}`,
          userId: args.userId,
          orgId: args.orgId,
        },
        signal,
      );
      signal.throwIfAborted();
      if (access.status === "not_found") {
        return null;
      }
      if (access.status !== "ok") {
        throw new Error(access.message);
      }
      if (access.body.deploymentId !== deploymentId) {
        throw new Error(
          "Authorized website does not match the current version",
        );
      }
    }
    // An active publication cannot substitute for a newer owner-private source
    // named by the current catalog projection.
    if (
      policy.artifactId !== catalog.id ||
      (catalog.kind !== "hosted-site" && catalog.kind !== "presentation") ||
      (catalog.sourceUrl !== null &&
        catalog.sourceUrl !== (deployment.artifactUrl ?? deployment.url))
    ) {
      return null;
    }
    const preview = await set(
      createHostedSitePreviewGrant$,
      {
        siteId,
        deploymentId,
        prefix: deployment.r2Prefix,
        revision: policy.revision,
        ...(deployment.manifest.immutableContent === true
          ? { immutableContent: true as const }
          : {}),
      },
      signal,
    );
    const cover = catalog.thumbnail?.url;
    signal.throwIfAborted();
    const summary = ownerArtifactSummary(args.target, isOwner);
    return {
      detail: viewerDetail({
        ...summary,
        kind: catalog.kind,
        thumbnail: cover ? { url: cover } : null,
        sourceUrl: isOwner ? summary.sourceUrl : preview.url,
        site: {
          id: policy.site.id,
          slug: policy.site.requestedSlug ?? policy.site.slug,
          publicSlug: policy.site.publicSlug,
          url: preview.url,
          deploymentVersion: deployment.manifest.deploymentVersion ?? null,
          entrypoint: deployment.entrypoint,
          spaFallback: deployment.spaFallback,
        },
        isOwner,
      }),
      category: catalog.category ?? "other",
    };
  },
);

function isUsableFavoriteOriginalFile(
  original: typeof files.$inferSelect | undefined,
  catalog: typeof artifacts.$inferSelect,
): original is typeof files.$inferSelect & {
  readonly storageKey: string;
  readonly filename: string;
} {
  return (
    original !== undefined &&
    original.deletedAt === null &&
    original.ownerUserId === catalog.authorUserId &&
    original.orgId === catalog.orgId &&
    Boolean(original.storageKey) &&
    Boolean(original.filename)
  );
}

function resolveFavoriteLiveFile(
  original: typeof files.$inferSelect,
  detailRow: typeof files.$inferSelect,
  currentFileId: string | null,
): PrivateArtifactRecord | null {
  const privateOriginal = privateArtifactFromRow(original);
  if (!privateOriginal || !currentFileId) {
    return privateOriginal;
  }
  const privateCurrent = privateArtifactFromRow(detailRow);
  return privateCurrent?.isReady &&
    privateCurrent.orgId === privateOriginal.orgId &&
    privateCurrent.userId === privateOriginal.userId
    ? { ...privateCurrent, id: privateOriginal.id }
    : null;
}

const favoriteFileFacts$ = command(
  async (
    { get, set },
    catalog: typeof artifacts.$inferSelect,
    signal: AbortSignal,
  ) => {
    let fileId: string | null = null;
    let image: {
      readonly model: string | null;
      readonly provider: string | null;
    } | null = null;
    if (catalog.kind === "file") {
      fileId = catalog.entityId;
    } else if (catalog.kind === "image") {
      const [row] = await get(db$)
        .select({
          fileId: imageArtifacts.fileId,
          model: imageArtifacts.model,
          provider: imageArtifacts.provider,
        })
        .from(imageArtifacts)
        .where(eq(imageArtifacts.id, catalog.entityId))
        .limit(1);
      signal.throwIfAborted();
      if (row) {
        fileId = row.fileId;
        image = { model: row.model, provider: row.provider };
      }
    }
    if (!fileId) {
      return null;
    }
    const ids =
      catalog.currentFileId && catalog.currentFileId !== fileId
        ? [fileId, catalog.currentFileId]
        : [fileId];
    const rows = await get(db$)
      .select()
      .from(files)
      .where(inArray(files.id, ids));
    signal.throwIfAborted();
    const original = rows.find((row) => {
      return row.id === fileId;
    });
    if (!isUsableFavoriteOriginalFile(original, catalog)) {
      return null;
    }
    const detailRow = catalog.currentFileId
      ? rows.find((row) => {
          return row.id === catalog.currentFileId;
        })
      : original;
    if (!detailRow?.storageKey || !detailRow.filename) {
      return null;
    }
    const sourceUrl = await set(
      resolveFileUrl$,
      {
        id: original.id,
        storageKey: original.storageKey,
        filename: original.filename,
      },
      signal,
    );
    const liveFile = resolveFavoriteLiveFile(
      original,
      detailRow,
      catalog.currentFileId,
    );
    return { fileId, sourceUrl, liveFile, detailRow, image };
  },
);

const favoriteFileLocation$ = command(
  async (
    { get, set },
    args: {
      readonly fileId: string;
      readonly sourceUrl: string;
      readonly file: PrivateArtifactRecord | null;
      readonly catalog: typeof artifacts.$inferSelect;
      readonly owner: Viewer;
      readonly viewer: Viewer;
    },
    signal: AbortSignal,
  ) => {
    const { file, catalog } = args;
    // Private records always take precedence over a historical public URL.
    const publicKey = file ? null : publicArtifactKeyFromUrl(args.sourceUrl);
    const isOwner =
      args.owner.userId === args.viewer.userId &&
      args.owner.orgId === args.viewer.orgId;
    let preview: {
      readonly url: string;
      readonly previewImageUrl?: string;
    } | null = null;
    if (file) {
      if (!file.isReady) {
        return null;
      }
      if (isOwner) {
        const signed = await set(
          resolveArtifactPreviewUrl$,
          { bucket: file.bucket, key: file.key, signingDate: nowDate() },
          signal,
        );
        const cover = await set(
          uploadedArtifactPreviewImageUrl$,
          { id: args.fileId, ...args.owner },
          signal,
        );
        preview = {
          url: signed.url,
          ...(cover ? { previewImageUrl: cover } : {}),
        };
      } else {
        preview =
          (await set(
            resolveInvitedArtifactFile$,
            {
              file,
              userId: args.viewer.userId,
              artifact: {
                id: catalog.id,
                currentFileId: catalog.currentFileId,
                publicEditor:
                  catalog.visibility === "public" &&
                  catalog.publicRole === "editor" &&
                  !catalog.logicalKey.startsWith("shared-thread:"),
                kind: catalog.kind,
                title: catalog.title,
                visibility: catalog.visibility,
                thumbnail: catalog.thumbnail,
                updatedAt: catalog.updatedAt,
              },
            },
            signal,
          )) ??
          (await set(
            resolveArtifactTargetShare$,
            {
              target: { kind: "file", id: args.fileId },
              targetId: args.fileId,
              userId: args.viewer.userId,
            },
            signal,
          ));
      }
    } else if (isOwner || publicKey !== null) {
      // Public authority is the recognized durable object, never accessLevel.
      preview = { url: args.sourceUrl };
    }
    if (!preview) {
      const published = await set(
        resolvePublicArtifactUrl$,
        { kind: "file", id: args.fileId },
        signal,
      );
      preview = published ? { url: published.downloadUrl } : null;
    }
    signal.throwIfAborted();
    if (!preview) {
      return null;
    }
    const object = file
      ? await get(s3ObjectHead(file.bucket, file.key))
      : publicKey !== null
        ? await get(
            s3ObjectHead(env("R2_USER_ARTIFACTS_BUCKET_NAME"), publicKey),
          )
        : null;
    signal.throwIfAborted();
    return object?.kind === "missing" ? null : preview;
  },
);

const readFileFavorite$ = command(
  async (
    { set },
    args: TargetRead,
    signal: AbortSignal,
  ): Promise<ReadableFavorite | null> => {
    const catalog = args.target.artifact;
    const owner = { orgId: catalog.orgId, userId: catalog.authorUserId };
    const facts = await set(favoriteFileFacts$, catalog, signal);
    if (!facts) {
      return null;
    }
    const preview = await set(
      favoriteFileLocation$,
      {
        fileId: facts.fileId,
        sourceUrl: facts.sourceUrl,
        file: facts.liveFile,
        catalog,
        owner,
        viewer: args,
      },
      signal,
    );
    if (!preview) {
      return null;
    }
    const isOwner = owner.userId === args.userId && owner.orgId === args.orgId;
    const summary = ownerArtifactSummary(args.target, isOwner);
    const filename = facts.detailRow.filename!;
    const contentType = facts.detailRow.contentType || inferMimetype(filename);
    const cover =
      preview.previewImageUrl ??
      (contentType.startsWith("image/") ? preview.url : null);
    const file = {
      id: facts.fileId,
      filename,
      contentType,
      size: facts.detailRow.sizeBytes ?? 0,
      url: preview.url,
      previewImageUrl: cover,
    };
    const common = {
      ...summary,
      file,
      thumbnail: cover ? { url: cover } : null,
      sourceUrl: isOwner ? summary.sourceUrl : preview.url,
      isOwner,
    };
    const detail: ArtifactFavoriteDetail = facts.image
      ? {
          ...common,
          kind: "image",
          model: facts.image.model,
          provider: facts.image.provider,
        }
      : summary.kind === "avatar"
        ? { ...common, kind: "avatar", model: null, durationSeconds: null }
        : { ...common, kind: "file" };
    return {
      detail: viewerDetail(detail),
      category: catalog.category ?? "other",
    };
  },
);

export const readFavoriteArtifactRow$ = command(
  async (
    { set },
    args: TargetRead,
    signal: AbortSignal,
  ): Promise<ReadableFavorite | null> => {
    if (isSharedThreadArtifactLogicalKey(args.target.artifact.logicalKey)) {
      return await set(readSharedThreadFavorite$, args, signal);
    }
    return args.target.artifact.logicalKey.startsWith("site:")
      ? await set(readSiteFavorite$, args, signal)
      : await set(readFileFavorite$, args, signal);
  },
);

/** Authorize the CURRENT projection, never the older target named by a grant. */
export const readFavoriteArtifact$ = command(
  async (
    { get, set },
    args: Viewer & { readonly artifactId: string },
    signal: AbortSignal,
  ) => {
    const [target] = await get(db$)
      .select({
        artifact: artifacts,
        sourceChatThreadId: chatThreads.id,
      })
      .from(artifacts)
      .leftJoin(chatThreads, ownedChatThreadJoin(args))
      .where(
        and(eq(artifacts.id, args.artifactId), isNull(artifacts.deletedAt)),
      )
      .limit(1);
    signal.throwIfAborted();
    return target
      ? await set(readFavoriteArtifactRow$, { ...args, target }, signal)
      : null;
  },
);

const favoriteDeploymentSiteId$ = command(
  async ({ get }, deploymentId: string, signal: AbortSignal) => {
    const db = get(db$);
    const [deployment] = await db
      .select({ siteId: hostedDeployments.siteId })
      .from(hostedDeployments)
      .where(eq(hostedDeployments.id, deploymentId))
      .union(
        db
          .select({ siteId: privateHostedDeployments.siteId })
          .from(privateHostedDeployments)
          .where(eq(privateHostedDeployments.id, deploymentId)),
      )
      .limit(1);
    signal.throwIfAborted();
    return deployment?.siteId;
  },
);

const favoriteReferenceIdentity$ = command(
  async (
    { get, set },
    reference: { readonly id: string | null; readonly hash: string },
    signal: AbortSignal,
  ) => {
    let fileId = reference.id ?? undefined;
    let shareId = reference.id ?? undefined;
    if (reference.id) {
      const [file] = await get(db$)
        .select({ id: files.id })
        .from(files)
        .where(eq(files.id, reference.id))
        .limit(1);
      signal.throwIfAborted();
      if (file) {
        return { fileId: file.id, siteId: undefined };
      }
    }
    let siteId: string | undefined;
    if (!reference.id) {
      const record = await set(
        artifactReferenceRecord$,
        reference.hash,
        signal,
      );
      if (!record || record.version === 3) {
        return null;
      }
      if (record.version === 1) {
        shareId = record.shareId;
      } else if (record.target.kind === "file") {
        fileId = record.target.id;
      } else {
        siteId = await set(favoriteDeploymentSiteId$, record.target.id, signal);
      }
    }
    if (shareId) {
      const policy = await set(
        probeLegacyArtifactSharePolicy$,
        { shareId },
        signal,
      );
      if (policy?.target.kind === "file") {
        fileId = policy.target.id;
      } else if (policy?.target.kind === "html") {
        siteId = policy.target.siteId;
      }
    }
    return { fileId, siteId };
  },
);

const favoriteSiteIdFromSlug$ = command(
  async ({ get, set }, slug: string, signal: AbortSignal) => {
    const deploymentId = uuid().safeParse(
      slug.startsWith("dpl-") ? slug.slice(4) : null,
    );
    if (deploymentId.success) {
      return await set(favoriteDeploymentSiteId$, deploymentId.data, signal);
    }
    const [site] = await get(db$)
      .select({ id: hostedSites.id })
      .from(hostedSites)
      .where(eq(hostedSites.publicSlug, slug))
      .limit(1);
    signal.throwIfAborted();
    return site?.id;
  },
);

const favoritePublicFileReference$ = command(
  async ({ set }, url: URL, signal: AbortSignal) => {
    const record = await set(
      readArtifactDeliveryRecord$,
      { kind: "file", alias: url.pathname.slice(1) },
      signal,
    );
    if (!record) {
      // Durable CDN files can predate the delivery registry.
      return { reference: null, urls: [] };
    }
    if (record.kind === "publication" && record.targetKind === "file") {
      return {
        reference: { id: record.shareId, hash: record.publicToken },
        urls: [],
      };
    }
    if (record.kind !== "legacy-file") {
      // A conversation's nested resources are never standalone favorites.
      return null;
    }
    const source = new URL(
      buildFileUrlFromKey(
        record.key,
        linkLayoutFromSegment(record.publicBrand),
      ),
    );
    const canonical = canonicalOkouArtifactCatalogUrl(source);
    return {
      reference: null,
      urls: canonical ? [source.href, canonical] : [source.href],
    };
  },
);

/** Link parsing finds identity only. readFavoriteArtifact$ owns authorization. */
export const favoriteArtifactIdFromUrl$ = command(
  async ({ get, set }, url: string, signal: AbortSignal) => {
    const address = messageArtifactAddress(url);
    if (!address) {
      return null;
    }
    let fileId: string | null | undefined = address.fileId;
    let siteId: string | undefined;
    let threadId: string | undefined;
    let reference: {
      readonly id: string | null;
      readonly hash: string;
    } | null = address.reference;
    const publicFiles = env("PUBLIC_ARTIFACT_SHARES_BASE_URL");
    const publicFile =
      publicFiles &&
      address.url.origin === new URL(publicFiles).origin &&
      isArtifactDeliveryFilePath(address.url.pathname);
    if (publicFile) {
      const delivery = await set(
        favoritePublicFileReference$,
        address.url,
        signal,
      );
      if (!delivery) {
        return null;
      }
      reference = delivery.reference;
      address.urls.push(...delivery.urls);
    }
    if (reference) {
      const identity = await set(favoriteReferenceIdentity$, reference, signal);
      if (!identity) {
        return null;
      }
      fileId = identity.fileId;
      siteId = identity.siteId;
    }
    if (address.siteSlug && !publicFile) {
      siteId = await set(favoriteSiteIdFromSlug$, address.siteSlug, signal);
    }
    const localThread = /^\/share\/threads\/([0-9a-f-]+)\/?$/u.exec(
      address.url.pathname,
    );
    // An arbitrary origin cannot spoof a shared-thread link by copying its path.
    if (localThread && address.local) {
      const parsed = uuid().safeParse(localThread[1]);
      if (parsed.success) {
        threadId = parsed.data;
      }
    }
    const validFile = uuid().safeParse(fileId);
    const identity = or(
      siteId ? siteArtifactIdentityPredicate(siteId) : undefined,
      threadId
        ? eq(artifacts.logicalKey, sharedThreadArtifactLogicalKey(threadId))
        : undefined,
      validFile.success
        ? fileOrImageArtifactPredicate(validFile.data)
        : undefined,
      inArray(artifacts.sourceUrl, address.urls),
      inArray(artifacts.aliasUrl, address.urls),
    );
    const [artifact] = await get(db$)
      .select({ id: artifacts.id })
      .from(artifacts)
      .where(and(identity, isNull(artifacts.deletedAt)))
      .limit(1);
    signal.throwIfAborted();
    return artifact?.id ?? null;
  },
);
