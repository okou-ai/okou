import { command } from "ccstate";
import { and, desc, eq, inArray, isNull, or } from "drizzle-orm";
import { uuid } from "zod";
import type { ArtifactCatalogCategory } from "@okouai/api-contracts/contracts/artifact-catalog";
import { isArtifactDeliveryFilePath } from "@okouai/api-contracts/contracts/artifact-delivery";
import type { ArtifactFavoriteDetail } from "@okouai/api-contracts/contracts/artifact-favorites";
import { linkLayoutFromSegment } from "@okouai/api-contracts/contracts/link-layout";
import { artifacts, imageArtifacts } from "@okouai/db/schema/artifact";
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
import { nowDate } from "../../lib/time";
import {
  isSharedThreadArtifactLogicalKey,
  sharedThreadArtifactAuthorUserId,
  sharedThreadArtifactLogicalKey,
} from "../../lib/shared-thread-artifact";
import { db$ } from "../external/db";
import { s3ObjectHead } from "../external/s3";
import { getArtifactCatalogEntry$ } from "./artifact-catalog.service";
import { readArtifactDeliveryRecord$ } from "./artifact-delivery.service";
import { artifactReferenceRecord$ } from "./artifact-reference.service";
import { publicArtifactKeyFromUrl } from "./artifact-storage.service";
import { messageArtifactAddress } from "./message-artifact.service";
import {
  privateArtifactRecord$,
  resolveFileUrl$,
} from "./private-artifact-storage.service";
import { resolveInvitedArtifactFile$ } from "./artifact-file-share-access.service";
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
  readonly category: ArtifactCatalogCategory | null;
}

interface TargetRead extends Viewer {
  readonly target: CatalogTarget;
}

interface ReadableFavorite {
  readonly detail: ArtifactFavoriteDetail;
  readonly category: ArtifactCatalogCategory;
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
    const detail = await set(
      getArtifactCatalogEntry$,
      { artifactId: catalog.id, orgId: thread.orgId, userId: thread.userId },
      signal,
    );
    return detail
      ? {
          detail: viewerDetail({
            ...detail,
            isOwner:
              thread.userId === args.userId && thread.orgId === args.orgId,
          }),
          category: args.target.category ?? "other",
        }
      : null;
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
    // This owner-only helper projects metadata AFTER the viewer is authorized.
    const detail = await set(
      getArtifactCatalogEntry$,
      { artifactId: catalog.id, ...owner },
      signal,
    );
    // An active publication cannot substitute for a newer owner-private source
    // named by the current catalog projection.
    if (
      !detail ||
      !("site" in detail) ||
      detail.site.id !== siteId ||
      detail.site.deploymentVersion !==
        (deployment.manifest.deploymentVersion ?? null) ||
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
    return {
      detail: viewerDetail({
        ...detail,
        thumbnail: cover ? { url: cover } : null,
        sourceUrl: isOwner ? detail.sourceUrl : preview.url,
        site: { ...detail.site, url: preview.url },
        isOwner,
      }),
      category: args.target.category ?? "other",
    };
  },
);

const favoriteFileSource$ = command(
  async (
    { get, set },
    catalog: typeof artifacts.$inferSelect,
    signal: AbortSignal,
  ) => {
    let fileId = catalog.kind === "file" ? catalog.entityId : null;
    if (catalog.kind === "image") {
      const [image] = await get(db$)
        .select({ fileId: imageArtifacts.fileId })
        .from(imageArtifacts)
        .where(eq(imageArtifacts.id, catalog.entityId))
        .limit(1);
      signal.throwIfAborted();
      fileId = image?.fileId ?? null;
    }
    if (!fileId) {
      return null;
    }
    const [source] = await get(db$)
      .select({
        id: files.id,
        storageKey: files.storageKey,
        filename: files.filename,
      })
      .from(files)
      .where(
        and(
          eq(files.id, fileId),
          eq(files.ownerUserId, catalog.authorUserId),
          eq(files.orgId, catalog.orgId),
          isNull(files.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!source?.storageKey || !source.filename) {
      return null;
    }
    const url = await set(
      resolveFileUrl$,
      {
        id: source.id,
        storageKey: source.storageKey,
        filename: source.filename,
      },
      signal,
    );
    return { id: source.id, url };
  },
);

const favoriteFileLocation$ = command(
  async (
    { get, set },
    args: {
      readonly fileId: string;
      readonly sourceUrl: string;
      readonly owner: Viewer;
      readonly viewer: Viewer;
    },
    signal: AbortSignal,
  ) => {
    const file = await set(privateArtifactRecord$, args.fileId, signal);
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
            { file, userId: args.viewer.userId },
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
    const source = await set(favoriteFileSource$, catalog, signal);
    if (!source) {
      return null;
    }
    const preview = await set(
      favoriteFileLocation$,
      { fileId: source.id, sourceUrl: source.url, owner, viewer: args },
      signal,
    );
    if (!preview) {
      return null;
    }
    const detail = await set(
      getArtifactCatalogEntry$,
      { artifactId: catalog.id, ...owner },
      signal,
    );
    if (!detail || !("file" in detail) || detail.file.id !== source.id) {
      return null;
    }
    const isOwner = owner.userId === args.userId && owner.orgId === args.orgId;
    const cover =
      preview.previewImageUrl ??
      (detail.file.contentType.startsWith("image/") ? preview.url : null);
    return {
      detail: viewerDetail({
        ...detail,
        file: { ...detail.file, url: preview.url, previewImageUrl: cover },
        thumbnail: cover ? { url: cover } : null,
        sourceUrl: isOwner ? detail.sourceUrl : preview.url,
        isOwner,
      }),
      category: args.target.category ?? "other",
    };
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
        category: artifacts.category,
      })
      .from(artifacts)
      .where(
        and(eq(artifacts.id, args.artifactId), isNull(artifacts.deletedAt)),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!target) {
      return null;
    }
    if (isSharedThreadArtifactLogicalKey(target.artifact.logicalKey)) {
      return await set(readSharedThreadFavorite$, { ...args, target }, signal);
    }
    return target.artifact.logicalKey.startsWith("site:")
      ? await set(readSiteFavorite$, { ...args, target }, signal)
      : await set(readFileFavorite$, { ...args, target }, signal);
  },
);

const favoriteDeploymentSiteId$ = command(
  async ({ get }, deploymentId: string, signal: AbortSignal) => {
    const [deployment] = await get(db$)
      .select({ siteId: hostedDeployments.siteId })
      .from(hostedDeployments)
      .where(eq(hostedDeployments.id, deploymentId))
      .union(
        get(db$)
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
        ? or(
            and(
              eq(artifacts.kind, "file"),
              eq(artifacts.entityId, validFile.data),
            ),
            and(
              eq(artifacts.kind, "image"),
              inArray(
                artifacts.entityId,
                get(db$)
                  .select({ id: imageArtifacts.id })
                  .from(imageArtifacts)
                  .where(eq(imageArtifacts.fileId, validFile.data)),
              ),
            ),
          )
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
