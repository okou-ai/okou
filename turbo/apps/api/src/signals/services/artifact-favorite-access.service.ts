import {
  fileOrImageArtifactPredicate,
  readLiveArtifactFiles$,
} from "./artifact-file-share-access.service";
import { command } from "ccstate";
import { and, desc, eq, inArray, isNull, or } from "drizzle-orm";
import { uuid } from "zod";
import type { ArtifactCatalogCategory } from "@okouai/api-contracts/contracts/artifact-catalog";
import { isArtifactDeliveryFilePath } from "@okouai/api-contracts/contracts/artifact-delivery";
import type { ArtifactFavoriteDetail } from "@okouai/api-contracts/contracts/artifact-favorites";
import {
  CURRENT_LINK_LAYOUT,
  linkLayoutFromSegment,
} from "@okouai/api-contracts/contracts/link-layout";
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
  type PrivateArtifactRecord,
} from "./private-artifact-storage.service";
import { readArtifactViewerGrants$ } from "./artifact-email-invitations.service";
import {
  artifactPreviewUrlKey,
  resolveArtifactPreviewUrls$,
} from "./artifact-preview-url.service";
import { uploadedArtifactPreviewImageUrls$ } from "./uploaded-artifact.service";
import { sharedFileCovers$ } from "./video-poster.service";
import { sharedThreadArtifactsReadable$ } from "./shared-thread-artifacts.service";
import {
  readHostedSitePolicies$,
  readableSiteIds$,
  isClerkOrgMember$,
} from "./hosted-site-access.service";
import { createHostedSitePreviewGrants$ } from "./private-hosted-preview.service";
import { resolveHostedPreviewCovers$ } from "./hosted-preview.service";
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

interface FavoriteTarget {
  readonly index: number;
  readonly target: CatalogTarget;
}

interface FavoriteGroup extends Viewer {
  readonly items: readonly FavoriteTarget[];
}

const readSharedThreadFavorites$ = command(
  async ({ get, set }, args: FavoriteGroup, signal: AbortSignal) => {
    const results = new Map<number, ReadableFavorite>();
    const ids = new Set(
      args.items.map(({ target }) => {
        return target.artifact.entityId;
      }),
    );
    const rows = await get(db$)
      .select({
        id: sharedThreads.id,
        userId: sharedThreads.userId,
        orgId: sharedThreads.orgId,
        hasArtifactSnapshot: sharedThreads.hasArtifactSnapshot,
        linkLayoutSegment: sharedThreads.linkLayoutSegment,
      })
      .from(sharedThreads)
      .where(inArray(sharedThreads.id, [...ids]));
    signal.throwIfAborted();
    const threads = new Map(
      rows.map((row) => {
        return [row.id, row];
      }),
    );
    // Snapshot policies live in R2. Only their identities come from SQL.
    await Promise.all(
      args.items.map(async ({ index, target }) => {
        const catalog = target.artifact;
        const thread = threads.get(catalog.entityId);
        if (
          !thread ||
          thread.orgId !== catalog.orgId ||
          catalog.authorUserId !==
            sharedThreadArtifactAuthorUserId(thread.userId) ||
          !(await set(
            sharedThreadArtifactsReadable$,
            thread,
            args.userId,
            signal,
          ))
        ) {
          return;
        }
        const isOwner =
          thread.userId === args.userId && thread.orgId === args.orgId;
        results.set(index, {
          detail: viewerDetail({
            ...ownerArtifactSummary(target, isOwner),
            kind: "shared-thread",
            sharedThreadId: thread.id,
            sharedThread: { id: thread.id },
            isOwner,
          }),
          category: catalog.category ?? "other",
        });
      }),
    );
    signal.throwIfAborted();
    return results;
  },
);

const readFavoriteDeployments$ = command(
  async (
    { get },
    args: Viewer,
    activeIds: string[],
    privateIds: string[],
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const deployments = new Map<
      string,
      typeof hostedDeployments.$inferSelect
    >();
    if (activeIds.length) {
      const rows = await db
        .select()
        .from(hostedDeployments)
        .where(
          and(
            inArray(hostedDeployments.id, activeIds),
            eq(hostedDeployments.status, "ready"),
          ),
        );
      signal.throwIfAborted();
      for (const row of rows) {
        deployments.set(row.siteId, row);
      }
    }
    if (privateIds.length) {
      const d = privateHostedDeployments;
      const rows = await db
        .selectDistinctOn([d.siteId])
        .from(d)
        .where(
          and(
            inArray(d.siteId, privateIds),
            eq(d.userId, args.userId),
            eq(d.orgId, args.orgId),
            eq(d.status, "ready"),
          ),
        )
        .orderBy(d.siteId, desc(d.createdAt));
      signal.throwIfAborted();
      for (const row of rows) {
        deployments.set(row.siteId, row);
      }
    }
    return deployments;
  },
);

const readableFavoriteSites$ = command(
  async ({ set }, args: FavoriteGroup, signal: AbortSignal) => {
    const items = new Map(
      args.items.map((item) => {
        return [item.target.artifact.id, item];
      }),
    );
    const ids = new Set(
      args.items.map(({ target }) => {
        return uuid().parse(target.artifact.logicalKey.slice("site:".length));
      }),
    );
    const policies = await set(readHostedSitePolicies$, [...ids], signal);
    const activeIds: string[] = [];
    const privateIds: string[] = [];
    const candidates = policies.flatMap((policy) => {
      const { site, artifactId } = policy;
      const item = artifactId && items.get(artifactId);
      if (!item) {
        return [];
      }
      const catalog = item.target.artifact;
      if (
        catalog.logicalKey !== "site:" + site.id ||
        catalog.authorUserId !== site.userId ||
        catalog.orgId !== site.orgId ||
        (catalog.kind !== "hosted-site" && catalog.kind !== "presentation")
      ) {
        return [];
      }
      const isOwner = site.userId === args.userId && site.orgId === args.orgId;
      // Exact deployment downloads admit historical private versions only
      // for their creator in the original workspace.
      if (site.activeDeploymentId) {
        activeIds.push(site.activeDeploymentId);
      } else if (isOwner) {
        privateIds.push(site.id);
      } else {
        return [];
      }
      return [{ ...item, policy, isOwner, kind: catalog.kind }];
    });
    const deployments = await set(
      readFavoriteDeployments$,
      args,
      activeIds,
      privateIds,
      signal,
    );
    const current = candidates.flatMap((candidate) => {
      const site = candidate.policy.site;
      const deployment = deployments.get(site.id);
      const source = candidate.target.artifact.sourceUrl;
      if (
        !deployment ||
        deployment.orgId !== site.orgId ||
        deployment.userId !== site.userId ||
        (site.activeDeploymentId &&
          deployment.id !== site.activeDeploymentId) ||
        (source !== null &&
          source !== (deployment.artifactUrl ?? deployment.url))
      ) {
        return [];
      }
      return [{ ...candidate, deployment }];
    });
    const allowed = await set(
      readableSiteIds$,
      current.map(({ policy }) => {
        return policy;
      }),
      args.userId,
      signal,
    );
    return current.filter(({ policy }) => {
      return allowed.has(policy.site.id);
    });
  },
);

const readSiteFavorites$ = command(
  async ({ set }, args: FavoriteGroup, signal: AbortSignal) => {
    const results = new Map<number, ReadableFavorite>();
    const readable = await set(readableFavoriteSites$, args, signal);
    const grants = await set(
      createHostedSitePreviewGrants$,
      readable.map(({ policy, deployment }) => {
        return {
          siteId: policy.site.id,
          deploymentId: deployment.id,
          prefix: deployment.r2Prefix,
          revision: policy.revision,
          ...(deployment.manifest.immutableContent === true
            ? { immutableContent: true as const }
            : {}),
        };
      }),
      signal,
    );
    // Viewers can read the published cover through the site grant. The
    // standalone file reference still belongs exclusively to the owner.
    const covers = await set(
      resolveHostedPreviewCovers$,
      readable.flatMap(({ deployment, isOwner }) => {
        if (isOwner) {
          return [];
        }
        return [
          {
            deploymentId: deployment.id,
            preview: deployment.manifest.preview,
            userId: deployment.userId,
            orgId: deployment.orgId,
            mismatchMessage:
              "Website cover belongs to another publication owner",
          },
        ];
      }),
      signal,
    );
    const signed = await set(
      resolveArtifactPreviewUrls$,
      { targets: [...covers.values()], signingDate: nowDate() },
      signal,
    );
    for (const {
      index,
      target,
      kind,
      policy,
      deployment,
      isOwner,
    } of readable) {
      const preview = grants.get(policy.site.id);
      if (!preview) {
        continue;
      }
      const catalog = target.artifact;
      const cover = covers.get(deployment.id);
      const image = cover && signed.get(artifactPreviewUrlKey(cover));
      if (cover && !image) {
        throw new Error("Private artifact preview URL was not resolved");
      }
      const thumbnailUrl = isOwner ? catalog.thumbnail?.url : image?.url;
      const summary = ownerArtifactSummary(target, isOwner);
      results.set(index, {
        detail: viewerDetail({
          ...summary,
          kind,
          thumbnail: thumbnailUrl ? { url: thumbnailUrl } : null,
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
      });
    }
    return results;
  },
);

function isUsableFavoriteFile(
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

interface FavoriteImageInfo {
  readonly model: string | null;
  readonly provider: string | null;
}

interface FavoriteFileFacts {
  readonly fileId: string;
  readonly detailRow: typeof files.$inferSelect;
  readonly image: FavoriteImageInfo | null;
}

interface FavoriteFilePreview {
  readonly url: string;
  readonly previewImageUrl?: string;
}

function buildReadableFileFavorite(args: {
  readonly target: CatalogTarget;
  readonly facts: FavoriteFileFacts;
  readonly preview: FavoriteFilePreview;
  readonly isOwner: boolean;
}): ReadableFavorite {
  const { target, facts, preview, isOwner } = args;
  const summary = ownerArtifactSummary(target, isOwner);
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
    category: target.artifact.category ?? "other",
  };
}

export interface FavoritePageRow {
  readonly artifactId: string;
  readonly createdAt: Date;
  readonly artifact: typeof artifacts.$inferSelect | null;
  readonly sourceChatThreadId: string | null;
}

export interface HydratedFavoritePageRow {
  readonly row: FavoritePageRow;
  readonly current: ReadableFavorite | null;
}

const loadFavoriteFilePageMaps$ = command(
  async (
    { get },
    catalogs: readonly (typeof artifacts.$inferSelect)[],
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const imageEntityIds = [
      ...new Set(
        catalogs.flatMap((catalog) => {
          return catalog.kind === "image" ? [catalog.entityId] : [];
        }),
      ),
    ];
    const imageById = new Map<
      string,
      { readonly fileId: string; readonly image: FavoriteImageInfo }
    >();
    if (imageEntityIds.length > 0) {
      const imageRows = await db
        .select({
          id: imageArtifacts.id,
          fileId: imageArtifacts.fileId,
          model: imageArtifacts.model,
          provider: imageArtifacts.provider,
        })
        .from(imageArtifacts)
        .where(inArray(imageArtifacts.id, imageEntityIds));
      signal.throwIfAborted();
      for (const row of imageRows) {
        imageById.set(row.id, {
          fileId: row.fileId,
          image: { model: row.model, provider: row.provider },
        });
      }
    }
    const fileIdSet = new Set<string>();
    for (const catalog of catalogs) {
      const fileId =
        catalog.kind === "file"
          ? catalog.entityId
          : catalog.kind === "image"
            ? (imageById.get(catalog.entityId)?.fileId ?? null)
            : null;
      if (fileId) {
        fileIdSet.add(fileId);
        if (catalog.currentFileId) {
          fileIdSet.add(catalog.currentFileId);
        }
      }
    }
    const fileById = new Map<string, typeof files.$inferSelect>();
    if (fileIdSet.size > 0) {
      const fileRows = await db
        .select()
        .from(files)
        .where(inArray(files.id, [...fileIdSet]));
      signal.throwIfAborted();
      for (const row of fileRows) {
        fileById.set(row.id, row);
      }
    }
    return { imageById, fileById };
  },
);

interface PrivateCandidate extends FavoriteTarget {
  readonly facts: FavoriteFileFacts & {
    readonly original: PrivateArtifactRecord;
  };
  readonly file: PrivateArtifactRecord;
  readonly isOwner: boolean;
  readonly cover?: string;
}

const readablePrivateFiles$ = command(
  async (
    { set },
    candidates: readonly PrivateCandidate[],
    userId: string,
    signal: AbortSignal,
  ) => {
    const shared = candidates.filter((item) => {
      return !item.isOwner;
    });
    const granted = await set(
      readArtifactViewerGrants$,
      shared.map(({ target }) => {
        return { artifactId: target.artifact.id, orgId: target.artifact.orgId };
      }),
      userId,
      signal,
    );
    const remaining = shared.filter((item) => {
      return !granted.has(item.target.artifact.id);
    });
    const live = await set(
      readLiveArtifactFiles$,
      remaining.map((item) => {
        return item.facts.original;
      }),
      signal,
    );
    const orgIds = new Set<string>();
    for (const { artifact, file } of live.values()) {
      if (artifact?.visibility === "organization") {
        orgIds.add(file.orgId);
      }
    }
    const memberships = new Set<string>();
    await Promise.all(
      [...orgIds].map(async (orgId) => {
        if (await set(isClerkOrgMember$, { orgId, userId }, signal)) {
          memberships.add(orgId);
        }
      }),
    );
    signal.throwIfAborted();
    return candidates.flatMap((item): PrivateCandidate[] => {
      const catalog = item.target.artifact;
      if (item.isOwner) {
        return [item];
      }
      if (granted.has(catalog.id)) {
        return [{ ...item, cover: catalog.thumbnail?.url }];
      }
      const current = live.get(item.file.id);
      const artifact = current?.artifact;
      if (
        !current?.file.isReady ||
        !artifact ||
        artifact.visibility === "private" ||
        (artifact.visibility === "organization" &&
          !memberships.has(current.file.orgId))
      ) {
        return [];
      }
      return [{ ...item, file: current.file, cover: artifact.thumbnail?.url }];
    });
  },
);

function favoriteFileCandidates(
  args: FavoriteGroup,
  {
    imageById,
    fileById,
  }: Awaited<ReturnType<typeof loadFavoriteFilePageMaps$.write>>,
) {
  const candidates: PrivateCandidate[] = [];
  const legacy: (FavoriteTarget & {
    facts: FavoriteFileFacts;
    isOwner: boolean;
    url: string;
    key: string | null;
  })[] = [];
  for (const item of args.items) {
    const catalog = item.target.artifact;
    const image =
      catalog.kind === "image" ? imageById.get(catalog.entityId) : undefined;
    const fileId = catalog.kind === "file" ? catalog.entityId : image?.fileId;
    if (!fileId) {
      continue;
    }
    const original = fileById.get(fileId);
    if (!isUsableFavoriteFile(original, catalog)) {
      continue;
    }
    const detailRow = catalog.currentFileId
      ? fileById.get(catalog.currentFileId)
      : original;
    if (!isUsableFavoriteFile(detailRow, catalog)) {
      continue;
    }
    const isOwner =
      catalog.authorUserId === args.userId && catalog.orgId === args.orgId;
    const privateOriginal = privateArtifactFromRow(original);
    const facts = { fileId, detailRow, image: image?.image ?? null };
    if (privateOriginal) {
      const current = catalog.currentFileId
        ? privateArtifactFromRow(detailRow)
        : privateOriginal;
      if (current?.isReady) {
        candidates.push({
          ...item,
          facts: { ...facts, original: privateOriginal },
          file: { ...current, id: fileId },
          isOwner,
        });
      }
      continue;
    }
    const url = buildFileUrlFromKey(original.storageKey, CURRENT_LINK_LAYOUT);
    const key = publicArtifactKeyFromUrl(url);
    if (isOwner || key !== null) {
      legacy.push({ ...item, facts, isOwner, url, key });
    }
  }
  return { candidates, legacy };
}

const readFavoriteFileRows$ = command(
  async ({ get, set }, args: FavoriteGroup, signal: AbortSignal) => {
    const results = new Map<number, ReadableFavorite>();
    const { imageById, fileById } = await set(
      loadFavoriteFilePageMaps$,
      args.items.map((item) => {
        return item.target.artifact;
      }),
      signal,
    );
    const { candidates, legacy } = favoriteFileCandidates(args, {
      imageById,
      fileById,
    });
    const readable = await set(
      readablePrivateFiles$,
      candidates,
      args.userId,
      signal,
    );
    // Only object storage reads fan out. Check presence before signing.
    await Promise.all(
      legacy.map(async ({ index, target, facts, isOwner, url, key }) => {
        if (
          key !== null &&
          (await get(s3ObjectHead(env("R2_USER_ARTIFACTS_BUCKET_NAME"), key)))
            .kind === "missing"
        ) {
          return;
        }
        results.set(
          index,
          buildReadableFileFavorite({
            target,
            facts,
            isOwner,
            preview: { url },
          }),
        );
      }),
    );
    signal.throwIfAborted();
    const checked = await Promise.all(
      readable.map(async (item) => {
        const head = await get(s3ObjectHead(item.file.bucket, item.file.key));
        return head.kind === "missing" ? null : item;
      }),
    );
    signal.throwIfAborted();
    const existing = checked.filter((item) => {
      return item !== null;
    });
    const signed = await set(
      resolveArtifactPreviewUrls$,
      {
        targets: existing.map(({ file }) => {
          return { bucket: file.bucket, key: file.key };
        }),
        signingDate: nowDate(),
      },
      signal,
    );
    const covers = await set(
      uploadedArtifactPreviewImageUrls$,
      {
        files: existing.flatMap((item) => {
          return item.isOwner ? [item.file] : [];
        }),
        userId: args.userId,
        orgId: args.orgId,
      },
      signal,
    );
    const sharedCovers = await set(
      sharedFileCovers$,
      existing.filter((item) => {
        return !item.isOwner;
      }),
      signal,
    );
    for (const { target, index, file, facts, isOwner } of existing) {
      const preview = signed.get(artifactPreviewUrlKey(file));
      if (!preview) {
        throw new Error("Private artifact preview URL was not resolved");
      }
      const thumbnail = (isOwner ? covers : sharedCovers).get(file.id);
      results.set(
        index,
        buildReadableFileFavorite({
          target,
          facts,
          isOwner,
          preview: {
            url: preview.url,
            ...(thumbnail ? { previewImageUrl: thumbnail } : {}),
          },
        }),
      );
    }
    return results;
  },
);

const resolveFavoriteTargets$ = command(
  async (
    { set },
    args: Viewer & { readonly targets: readonly (CatalogTarget | null)[] },
    signal: AbortSignal,
  ) => {
    const results: (ReadableFavorite | null)[] = Array.from(
      { length: args.targets.length },
      () => {
        return null;
      },
    );
    const threads: FavoriteTarget[] = [];
    const sites: FavoriteTarget[] = [];
    const files: FavoriteTarget[] = [];
    for (const [index, target] of args.targets.entries()) {
      if (!target) {
        continue;
      }
      const key = target.artifact.logicalKey;
      const group = isSharedThreadArtifactLogicalKey(key)
        ? threads
        : key.startsWith("site:")
          ? sites
          : files;
      group.push({ index, target });
    }
    const viewer = { userId: args.userId, orgId: args.orgId };
    const groups: ReadonlyMap<number, ReadableFavorite>[] = [];
    if (files.length) {
      groups.push(
        await set(readFavoriteFileRows$, { ...viewer, items: files }, signal),
      );
    }
    if (sites.length) {
      groups.push(
        await set(readSiteFavorites$, { ...viewer, items: sites }, signal),
      );
    }
    if (threads.length) {
      groups.push(
        await set(
          readSharedThreadFavorites$,
          { ...viewer, items: threads },
          signal,
        ),
      );
    }
    for (const group of groups) {
      for (const [index, favorite] of group) {
        results[index] = favorite;
      }
    }
    signal.throwIfAborted();
    return results;
  },
);

export const readFavoriteArtifactRows$ = command(
  async (
    { set },
    args: Viewer & { readonly rows: readonly FavoritePageRow[] },
    signal: AbortSignal,
  ): Promise<readonly HydratedFavoritePageRow[]> => {
    const resolved = await set(
      resolveFavoriteTargets$,
      {
        userId: args.userId,
        orgId: args.orgId,
        targets: args.rows.map((row) => {
          return row.artifact
            ? {
                artifact: row.artifact,
                sourceChatThreadId: row.sourceChatThreadId,
              }
            : null;
        }),
      },
      signal,
    );
    if (resolved.length !== args.rows.length) {
      throw new Error(
        `Favorite batch resolution length mismatch: expected ${args.rows.length}, got ${resolved.length}`,
      );
    }
    return args.rows.map((row, index) => {
      const current = resolved[index];
      if (current === undefined) {
        throw new Error(
          `Missing favorite batch resolution entry at index ${index}`,
        );
      }
      return { row, current };
    });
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
    if (!target) {
      return null;
    }
    const resolved = await set(
      resolveFavoriteTargets$,
      { userId: args.userId, orgId: args.orgId, targets: [target] },
      signal,
    );
    if (resolved.length !== 1 || resolved[0] === undefined) {
      throw new Error(
        `Expected single favorite resolution for artifact ${args.artifactId}`,
      );
    }
    return resolved[0];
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
