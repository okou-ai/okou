import { command } from "ccstate";
import { and, desc, eq, inArray, isNull, type SQL } from "drizzle-orm";
import { uuid } from "zod";
import { parseArtifactReference } from "@okouai/api-contracts/validators/artifact-references";
import { classifyMessageArtifact } from "@okouai/api-contracts/validators/message-artifact";
import type { MessageArtifactDetail } from "@okouai/api-contracts/contracts/message-artifact";
import { linkLayoutFromSegment } from "@okouai/api-contracts/contracts/link-layout";
import { derivePlatformServiceOrigin } from "@okouai/core/platform-service-origin";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifacts } from "@okouai/db/schema/artifact";
import { files } from "@okouai/db/schema/file";
import {
  hostedDeployments,
  hostedSites,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";
import { env } from "../../lib/env";
import {
  canonicalOkouArtifactCatalogUrl,
  OKOU_CDN_ARTIFACTS_ORIGIN,
  OKOU_SHORT_ARTIFACTS_ORIGIN,
  publicArtifactsBaseUrl,
} from "../../lib/file-url";
import { hostedLinkDomain, hostedLinkOrigin } from "../../lib/link-layout";
import { inferMimetype } from "../../lib/mimetype";
import { db$, type ReadonlyDb } from "../external/db";
import {
  fileOrImageArtifactPredicate,
  resolveCatalogFileId$,
} from "./artifact-file-share-access.service";
import type { ArtifactReferenceRecord } from "./artifact-reference.service";
import { probeLegacyArtifactSharePolicy$ } from "./artifact-share-probe.service";
import { siteArtifactIdentityPredicate } from "./hosted-site-artifact.service";
import { resolveFileUrl$ } from "./private-artifact-storage.service";
import {
  googleDriveArtifactStatusFields,
  googleDriveArtifactStatusLookup$,
} from "./google-drive-artifact-sync.service";
import { ownedGoogleDriveThreadContext$ } from "./artifact-google-drive-authorization.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { inspectStoredPresentation$ } from "./presentation-inspection.service";

interface Owner {
  readonly userId: string;
  readonly orgId: string;
}

const IMMUTABLE_DEPLOYMENT_HOST_PATTERN =
  /^dpl-([0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})$/u;

function publicationUrls(url: URL, local: boolean) {
  const legacy = local
    ? /^\/(f|artifacts)\/([^/]+)\/([^/]+)\/([^/]+)$/u.exec(url.pathname)
    : null;
  const urls = new Set([url.href]);
  if (local) {
    urls.add(url.pathname + url.search);
  }
  if (legacy) {
    const [, path, user, id, filename] = legacy;
    const storageUser =
      path === "f" && !/^(?:user$|user[_-])/u.test(user!)
        ? `user_${user}`
        : user;
    urls.add(
      `${publicArtifactsBaseUrl("legacy")}/artifacts/${storageUser}/${id}/${filename}`,
    );
  }
  const canonical = canonicalOkouArtifactCatalogUrl(url);
  if (canonical) {
    urls.add(canonical);
  }
  if (
    url.origin === OKOU_CDN_ARTIFACTS_ORIGIN &&
    url.pathname.startsWith("/artifacts/")
  ) {
    const short = new URL(
      url.pathname.slice("/artifacts".length) + url.search,
      OKOU_SHORT_ARTIFACTS_ORIGIN,
    );
    if (canonicalOkouArtifactCatalogUrl(short) === url.href) {
      urls.add(short.href);
    }
  }
  return urls;
}

export function messageArtifactAddress(value: string) {
  if (!value.startsWith("/") && !URL.canParse(value)) {
    return null;
  }
  if (value.startsWith("//") || /[\s\\]/u.test(value)) {
    return null;
  }
  const url = new URL(value, env("APP_URL"));
  if (
    !["https:", "http:"].includes(url.protocol) ||
    url.username ||
    url.password
  ) {
    return null;
  }
  url.hash = "";
  const app = new URL(env("APP_URL")).origin;
  const api = new URL(env("OKOU_API_BACKEND_URL")).origin;
  const local =
    url.origin === app ||
    url.origin === api ||
    (["www", "app", "platform", "api"] as const).some((service) => {
      return url.origin === derivePlatformServiceOrigin(app, service);
    });
  const reference = local
    ? parseArtifactReference(url.pathname + url.search)
    : null;
  const fileId =
    local && url.pathname === "/api/web/file-url"
      ? url.searchParams.get("file_id")
      : null;
  const urls = publicationUrls(url, local);
  let siteSlug: string | undefined;
  for (const layout of ["current", "legacy"] as const) {
    const domain = hostedLinkDomain(layout);
    const label = url.hostname.slice(0, -(domain.length + 1));
    if (
      url.hostname.endsWith(`.${domain}`) &&
      /^[a-z0-9][a-z0-9-]*$/u.test(label) &&
      url.origin === hostedLinkOrigin(layout, label)
    ) {
      siteSlug = label;
      urls.add(url.origin);
      urls.add(url.origin + "/");
    }
  }
  return { url, local, reference, fileId, urls: [...urls], siteSlug };
}

function fileById(db: ReadonlyDb, owner: Owner, id: string) {
  return db
    .select({
      id: files.id,
      storageKey: files.storageKey,
      filename: files.filename,
      contentType: files.contentType,
      sizeBytes: files.sizeBytes,
      origin: files.origin,
      createdAt: files.createdAt,
    })
    .from(files)
    .where(
      and(
        eq(files.id, id),
        eq(files.orgId, owner.orgId),
        eq(files.ownerUserId, owner.userId),
        isNull(files.deletedAt),
      ),
    )
    .limit(1);
}

function catalogBy(db: ReadonlyDb, owner: Owner, predicate: SQL | undefined) {
  return db
    .select({
      id: artifacts.id,
      kind: artifacts.kind,
      entityId: artifacts.entityId,
      title: artifacts.title,
      sourceUrl: artifacts.sourceUrl,
      thumbnail: artifacts.thumbnail,
      deletedAt: artifacts.deletedAt,
    })
    .from(artifacts)
    .where(
      and(
        eq(artifacts.orgId, owner.orgId),
        eq(artifacts.authorUserId, owner.userId),
        predicate,
      ),
    )
    .limit(1);
}

function siteBy(db: ReadonlyDb, owner: Owner, predicate: SQL) {
  return db
    .select({
      id: hostedSites.id,
      publicSlug: hostedSites.publicSlug,
      layout: hostedSites.linkLayoutSegment,
      activeDeploymentId: hostedSites.activeDeploymentId,
      deletedAt: hostedSites.deletedAt,
    })
    .from(hostedSites)
    .where(
      and(
        eq(hostedSites.orgId, owner.orgId),
        eq(hostedSites.userId, owner.userId),
        predicate,
      ),
    )
    .limit(1);
}

interface PreviewFile {
  url: string;
  filename: string;
  contentType: string;
  previewImageUrl?: string | null;
  artifactKind?: string;
  aliasUrl?: string;
}

export function messageArtifactPreview(
  file: PreviewFile,
): MessageArtifactDetail["preview"] {
  const { url, previewImageUrl } = file;
  const cover = previewImageUrl ? { coverUrl: previewImageUrl } : {};
  if (
    file.artifactKind === "hosted-site" ||
    file.artifactKind === "presentation-html"
  ) {
    return {
      kind:
        file.artifactKind === "hosted-site" ? "website" : "presentation-html",
      pageUrl: url,
      ...cover,
      ...(file.aliasUrl ? { aliasUrl: file.aliasUrl } : {}),
    };
  }
  const kind = classifyMessageArtifact(file);
  switch (kind) {
    case "image": {
      return {
        kind,
        imageUrl: url,
        ...(previewImageUrl ? { thumbnailUrl: previewImageUrl } : {}),
      };
    }
    case "video": {
      return {
        kind,
        playbackUrl: url,
        ...(previewImageUrl ? { posterUrl: previewImageUrl } : {}),
      };
    }
    case "audio": {
      return { kind, playbackUrl: url };
    }
    case "html": {
      return { kind, pageUrl: url, ...cover };
    }
    default: {
      return { kind, fileUrl: url };
    }
  }
}

type MessageAddress = NonNullable<ReturnType<typeof messageArtifactAddress>> & {
  readonly record: ArtifactReferenceRecord | null;
};

const resolveReferenceTarget$ = command(
  async (
    { get },
    owner: Owner,
    address: MessageAddress,
    signal: AbortSignal,
  ) => {
    const { reference, fileId, record } = address;
    if (reference?.id === null && (!record || record.version === 3)) {
      return null;
    }

    let targetId = reference?.id ?? fileId;
    let siteId: string | undefined;
    let deploymentId: string | undefined;
    if (record?.version === 2) {
      if (record.target.kind === "file") {
        targetId = record.target.id;
      } else {
        const [deployment] = await get(db$)
          .select({
            id: privateHostedDeployments.id,
            siteId: privateHostedDeployments.siteId,
          })
          .from(privateHostedDeployments)
          .where(
            and(
              eq(privateHostedDeployments.id, record.target.id),
              eq(privateHostedDeployments.orgId, owner.orgId),
              eq(privateHostedDeployments.userId, owner.userId),
            ),
          )
          .limit(1);
        signal.throwIfAborted();
        if (!deployment) {
          return null;
        }
        siteId = deployment.siteId;
        deploymentId = deployment.id;
      }
    }
    const shareId = record?.version === 1 ? record.shareId : reference?.id;
    return { targetId, siteId, deploymentId, shareId };
  },
);

const hostedDeploymentById$ = command(
  async ({ get }, owner: Owner, id: string, signal: AbortSignal) => {
    const [dep] = await get(db$)
      .select({ id: hostedDeployments.id, siteId: hostedDeployments.siteId })
      .from(hostedDeployments)
      .where(
        and(
          eq(hostedDeployments.id, id),
          eq(hostedDeployments.orgId, owner.orgId),
          eq(hostedDeployments.userId, owner.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return dep;
  },
);

async function loadHostedSiteDeploymentForMessage(
  db: ReadonlyDb,
  owner: Owner,
  site: Awaited<ReturnType<typeof siteBy>>[number],
  deploymentId: string | undefined,
  signal: AbortSignal,
) {
  const publicId = deploymentId ?? site.activeDeploymentId;
  const [publicDep] = publicId
    ? await db
        .select()
        .from(hostedDeployments)
        .where(
          and(
            eq(hostedDeployments.id, publicId),
            eq(hostedDeployments.siteId, site.id),
            eq(hostedDeployments.status, "ready"),
          ),
        )
        .limit(1)
    : [];
  signal.throwIfAborted();
  if (publicDep) {
    return { deployment: publicDep, isPublic: true };
  }
  const [privateDep] = await db
    .select()
    .from(privateHostedDeployments)
    .where(
      and(
        eq(privateHostedDeployments.siteId, site.id),
        eq(privateHostedDeployments.orgId, owner.orgId),
        eq(privateHostedDeployments.userId, owner.userId),
        eq(privateHostedDeployments.status, "ready"),
        deploymentId
          ? eq(privateHostedDeployments.id, deploymentId)
          : undefined,
      ),
    )
    .orderBy(desc(privateHostedDeployments.createdAt))
    .limit(1);
  signal.throwIfAborted();
  return privateDep ? { deployment: privateDep, isPublic: false } : null;
}

function formatHostedSiteMessageDetail(
  site: Awaited<ReturnType<typeof siteBy>>[number],
  catalog: Awaited<ReturnType<typeof catalogBy>>[number] | undefined,
  loaded: NonNullable<
    Awaited<ReturnType<typeof loadHostedSiteDeploymentForMessage>>
  >,
  fallbackHref: string,
): MessageArtifactDetail {
  const { deployment, isPublic } = loaded;
  const artifactKind =
    deployment.manifest.artifactKind ??
    (catalog?.kind === "presentation" ? "presentation-html" : "hosted-site");
  const aliasUrl =
    isPublic && site.activeDeploymentId
      ? hostedLinkOrigin(linkLayoutFromSegment(site.layout), site.publicSlug)
      : undefined;
  const stableUrl =
    deployment.artifactUrl ?? aliasUrl ?? catalog?.sourceUrl ?? fallbackHref;
  const filename =
    (catalog?.title ?? deployment.manifest.title ?? site.publicSlug) + ".html";
  const contentType = "text/html";
  return {
    url: stableUrl,
    filename,
    contentType,
    size: deployment.sizeBytes,
    preview: messageArtifactPreview({
      url: stableUrl,
      filename,
      contentType,
      artifactKind,
      aliasUrl,
      previewImageUrl: catalog?.thumbnail?.url ?? null,
    }),
    owner: {
      publicationId: deployment.id,
      fileId: site.id,
      artifactId: catalog?.id,
      createdAt: deployment.createdAt.toISOString(),
      ...(catalog?.title ? { title: catalog.title } : {}),
    },
  };
}

const hostedSiteMessageDetail$ = command(
  async (
    { get },
    args: {
      readonly owner: Owner;
      readonly site: Awaited<ReturnType<typeof siteBy>>[number];
      readonly deploymentId: string | undefined;
      readonly address: MessageAddress;
    },
    signal: AbortSignal,
  ): Promise<MessageArtifactDetail | null> => {
    const db = get(db$);
    const { owner, site, deploymentId, address } = args;
    const [catalog] = await catalogBy(
      db,
      owner,
      siteArtifactIdentityPredicate(site.id),
    );
    signal.throwIfAborted();
    if (catalog?.deletedAt) {
      return null;
    }
    const loaded = await loadHostedSiteDeploymentForMessage(
      db,
      owner,
      site,
      deploymentId,
      signal,
    );
    return loaded
      ? formatHostedSiteMessageDetail(site, catalog, loaded, address.url.href)
      : null;
  },
);

const lookupCatalogFileByUrls$ = command(
  async (
    { get, set },
    owner: Owner,
    urls: readonly string[],
    signal: AbortSignal,
  ) => {
    if (urls.length === 0) {
      return { catalog: undefined, file: undefined };
    }
    const db = get(db$);
    const [catalog] = await catalogBy(
      db,
      owner,
      inArray(
        artifacts.logicalKey,
        urls.map((url) => {
          return `file:${url}`;
        }),
      ),
    );
    signal.throwIfAborted();
    if (!catalog || catalog.deletedAt) {
      return { catalog, file: undefined };
    }
    const resolvedFileId = await set(
      resolveCatalogFileId$,
      catalog.kind,
      catalog.entityId,
      signal,
    );
    if (!resolvedFileId) {
      return { catalog, file: undefined };
    }
    const [file] = await fileById(db, owner, resolvedFileId);
    signal.throwIfAborted();
    return { catalog, file };
  },
);

const fileMessageDetail$ = command(
  async (
    { get, set },
    args: {
      readonly owner: Owner;
      readonly file: Awaited<ReturnType<typeof fileById>>[number];
      readonly catalog?: Awaited<ReturnType<typeof catalogBy>>[number];
    },
    signal: AbortSignal,
  ): Promise<MessageArtifactDetail | null> => {
    const { owner, file } = args;
    const [catalog] = args.catalog
      ? [args.catalog]
      : await catalogBy(get(db$), owner, fileOrImageArtifactPredicate(file.id));
    signal.throwIfAborted();

    // Principle 4: soft-deleting a file artifact in Library keeps the underlying
    // `files` record readable in chat for `(ownerUserId, orgId)`, without an
    // active Library `artifactId`.
    if (!file.storageKey || !file.filename) {
      return null;
    }
    const activeCatalog = catalog && !catalog.deletedAt ? catalog : undefined;
    const stableUrl =
      activeCatalog?.sourceUrl ??
      (await set(
        resolveFileUrl$,
        { id: file.id, storageKey: file.storageKey, filename: file.filename },
        signal,
      ));
    const contentType = file.contentType || inferMimetype(file.filename);
    const feature = FeatureSwitchKey.PresentationDeliveryActions;
    const inspect =
      file.filename.toLowerCase().endsWith(".pptx") &&
      isFeatureEnabled(
        feature,
        await set(
          loadUserFeatureSwitchContext$,
          owner.orgId,
          owner.userId,
          signal,
        ),
      );
    const presentationInspection = inspect
      ? await set(
          inspectStoredPresentation$,
          { storageKey: file.storageKey, sizeBytes: file.sizeBytes },
          signal,
        )
      : undefined;
    return {
      url: stableUrl,
      ...(presentationInspection !== undefined
        ? { presentationInspection }
        : {}),
      filename: file.filename,
      contentType,
      ...(file.sizeBytes !== null ? { size: file.sizeBytes } : {}),
      preview: messageArtifactPreview({
        url: stableUrl,
        filename: file.filename,
        contentType,
        previewImageUrl: activeCatalog?.thumbnail?.url ?? null,
      }),
      owner: {
        publicationId: file.id,
        fileId: file.id,
        artifactId: activeCatalog?.id,
        createdAt: file.createdAt.toISOString(),
        ...(activeCatalog?.title ? { title: activeCatalog.title } : {}),
      },
    };
  },
);

/** Follow the selected publication to its catalog and current site, each by its own identity. */
const resolveLegacyShareTarget$ = command(
  async (
    { get, set },
    owner: Owner,
    shareId: string,
    signal: AbortSignal,
  ): Promise<{
    readonly file?: Awaited<ReturnType<typeof fileById>>[number];
    readonly siteId?: string;
    readonly deploymentId?: string;
  }> => {
    const policy = await set(
      probeLegacyArtifactSharePolicy$,
      { shareId },
      signal,
    );
    if (
      !policy ||
      policy.ownerId !== owner.userId ||
      policy.orgId !== owner.orgId
    ) {
      return {};
    }
    if (policy.target.kind === "file") {
      const [file] = await fileById(get(db$), owner, policy.target.id);
      signal.throwIfAborted();
      return { file };
    }
    return { siteId: policy.target.siteId, deploymentId: policy.target.id };
  },
);

const resolveOwnedSiteForMessage$ = command(
  async (
    { get },
    owner: Owner,
    target: {
      readonly siteId?: string;
      readonly deploymentId?: string;
      readonly hasFile: boolean;
      readonly siteSlug?: string;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const [site] = target.siteId
      ? await siteBy(db, owner, eq(hostedSites.id, target.siteId))
      : !target.hasFile && target.siteSlug
        ? await siteBy(db, owner, eq(hostedSites.publicSlug, target.siteSlug))
        : [];
    signal.throwIfAborted();
    return site;
  },
);

export const ownedMessageArtifact$ = command(
  async (
    { get, set },
    owner: Owner,
    address: MessageAddress,
    signal: AbortSignal,
  ): Promise<MessageArtifactDetail | null> => {
    const target = await set(resolveReferenceTarget$, owner, address, signal);
    if (!target) {
      return null;
    }
    let { siteId, deploymentId } = target;
    const dplId =
      !siteId && address.siteSlug
        ? IMMUTABLE_DEPLOYMENT_HOST_PATTERN.exec(address.siteSlug)?.[1]
        : undefined;
    const dep = dplId
      ? await set(hostedDeploymentById$, owner, dplId, signal)
      : undefined;
    if (dep) {
      siteId = dep.siteId;
      deploymentId = dep.id;
    }

    let [file] =
      target.targetId && uuid().safeParse(target.targetId).success
        ? await fileById(get(db$), owner, target.targetId)
        : [];
    signal.throwIfAborted();

    if (!file && !siteId && target.shareId) {
      const legacy = await set(
        resolveLegacyShareTarget$,
        owner,
        target.shareId,
        signal,
      );
      file = legacy.file;
      siteId = legacy.siteId;
      deploymentId = legacy.deploymentId;
    }

    // Hosted site branch (never uses file-table placeholder rows).
    const site = await set(
      resolveOwnedSiteForMessage$,
      owner,
      {
        siteId,
        deploymentId,
        hasFile: Boolean(file),
        siteSlug: address.siteSlug,
      },
      signal,
    );
    if (site?.deletedAt || (siteId && !site)) {
      return null;
    }
    if (site) {
      return await set(
        hostedSiteMessageDetail$,
        { owner, site, deploymentId, address },
        signal,
      );
    }

    // URL lookup via `artifacts.logicalKey` when URL has no UUID or short ref.
    let catalog: Awaited<ReturnType<typeof catalogBy>>[number] | undefined;
    if (!file) {
      const resolved = await set(
        lookupCatalogFileByUrls$,
        owner,
        address.urls,
        signal,
      );
      catalog = resolved.catalog;
      file = resolved.file;
    }

    return file
      ? await set(fileMessageDetail$, { owner, file, catalog }, signal)
      : null;
  },
);

/** Provider status is independent of the URL-to-preview read. */
export const messageArtifactDriveStatus$ = command(
  async (
    { get, set },
    owner: Owner,
    publicationId: string,
    threadId: string,
    signal: AbortSignal,
  ) => {
    const context = { ...owner, threadId };
    if (!(await set(ownedGoogleDriveThreadContext$, context, signal))) {
      return null;
    }
    const [file] = await fileById(get(db$), owner, publicationId);
    signal.throwIfAborted();
    const driveFileId =
      file?.id ??
      (await set(hostedDeploymentById$, owner, publicationId, signal))?.id ??
      null;
    if (!driveFileId) {
      return null;
    }
    const source = { runId: null, fileId: driveFileId };
    const lookup = await set(
      googleDriveArtifactStatusLookup$,
      { ...context, source },
      signal,
    );
    return googleDriveArtifactStatusFields(lookup, source);
  },
);
