import type { HostedSiteManifest } from "@okouai/db/jsonb-contracts/hosted-site";
import { command } from "ccstate";
import {
  linkLayoutSegment,
  type LinkLayout,
} from "@okouai/api-contracts/contracts/link-layout";
import { hostedDeployments, hostedSites } from "@okouai/db/runtime/hosted-site";
import { and, eq, isNull, inArray, or } from "drizzle-orm";

import { badRequestMessage } from "../../lib/error";
import { env } from "../../lib/env";
import { hostedLinkDomain, hostedLinkScheme } from "../../lib/link-layout";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import {
  generateHostedSitesPresignedGetUrl,
  generatePresignedGetUrl,
} from "../external/s3";
import { safeUriComponentDecode, safeUrlParse } from "../utils";
import { resolveOwnedPublicArtifactKey$ } from "./artifact-storage.service";
import {
  artifactPreviewUrlKey,
  resolveArtifactPreviewUrls$,
  type ArtifactPreviewUrlTarget,
} from "./artifact-preview-url.service";
import {
  privateArtifactRecords$,
  resolveArtifactFileReference$,
} from "./private-artifact-storage.service";
import { resolveStoredUpload$ } from "./uploaded-artifact.service";
import {
  readableSiteIds$,
  readHostedSitePolicies$,
  type SitePolicy,
} from "./hosted-site-access.service";
import { createHostedSiteDownloadGrant$ } from "./hosted-site-download.service";

const IMMUTABLE_DEPLOYMENT_HOST_PATTERN =
  /^dpl-([0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12})$/u;
const PUBLIC_SLUG_PATTERN = /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/u;

interface ProviderReferenceUrlsArgs {
  readonly orgId: string;
  readonly userId: string;
  readonly urls: readonly string[];
}

interface HostedSiteUrlTarget {
  // A hosted link's host selects the layout it was issued in.
  readonly layout: LinkLayout;
  readonly publicSlug: string;
  readonly path: string;
}

interface HostedSiteDeploymentTarget {
  readonly policy: NonNullable<SitePolicy>;
  readonly manifest: HostedSiteManifest;
  readonly r2Prefix: string;
}

function publicSlugFromHostname(
  hostname: string,
  domain: string,
): string | null {
  const suffix = `.${domain.toLowerCase()}`;
  if (!hostname.endsWith(suffix)) {
    return null;
  }
  const publicSlug = hostname.slice(0, -suffix.length);
  return PUBLIC_SLUG_PATTERN.test(publicSlug) ? publicSlug : null;
}

function normalizeHostedSitePath(pathname: string): string | null {
  const decoded = safeUriComponentDecode(pathname);
  if (
    !decoded ||
    !decoded.startsWith("/") ||
    decoded.startsWith("//") ||
    decoded.includes("\\") ||
    decoded.includes("\0")
  ) {
    return null;
  }
  const segments = decoded.split("/").filter(Boolean);
  if (
    segments.some((segment) => {
      return segment === "." || segment === "..";
    })
  ) {
    return null;
  }
  return segments.length === 0 ? "/index.html" : `/${segments.join("/")}`;
}

function hostedSiteUrlTarget(value: string): HostedSiteUrlTarget | null {
  const url = safeUrlParse(value);
  if (!url || url.port) {
    return null;
  }
  const path = normalizeHostedSitePath(url.pathname);
  if (!path) {
    return null;
  }
  const hostname = url.hostname.toLowerCase();
  const matches = (["legacy", "current"] as const).flatMap((layout) => {
    if (url.protocol !== `${hostedLinkScheme(layout)}:`) {
      return [];
    }
    const publicSlug = publicSlugFromHostname(
      hostname,
      hostedLinkDomain(layout),
    );
    return publicSlug ? [{ layout, publicSlug, path }] : [];
  });
  return matches.length === 1 ? (matches[0] ?? null) : null;
}

const hostedReferenceDeployments$ = command(
  async (
    { get, set },
    targets: readonly HostedSiteUrlTarget[],
    args: ProviderReferenceUrlsArgs,
    signal: AbortSignal,
  ) => {
    const deployments = new Map<
      HostedSiteUrlTarget,
      HostedSiteDeploymentTarget
    >();
    if (!targets.length) {
      return deployments;
    }
    const ids = new Set<string>();
    const aliases = new Set<string>();
    for (const target of targets) {
      const id = IMMUTABLE_DEPLOYMENT_HOST_PATTERN.exec(target.publicSlug)?.[1];
      if (id) {
        ids.add(id);
      } else {
        aliases.add(target.publicSlug);
      }
    }
    const d = hostedDeployments;
    const site = hostedSites;
    const rows = await get(db$)
      .select({
        id: d.id,
        siteId: d.siteId,
        manifest: d.manifest,
        r2Prefix: d.r2Prefix,
        slug: site.publicSlug,
        activeId: site.activeDeploymentId,
        segment: site.linkLayoutSegment,
      })
      .from(d)
      .innerJoin(
        site,
        and(
          eq(site.id, d.siteId),
          eq(site.orgId, args.orgId),
          eq(site.linkLayoutSegment, d.linkLayoutSegment),
          isNull(site.deletedAt),
        ),
      )
      .where(
        and(
          eq(d.orgId, args.orgId),
          eq(d.status, "ready"),
          or(
            inArray(d.id, [...ids]),
            and(
              inArray(site.publicSlug, [...aliases]),
              eq(site.activeDeploymentId, d.id),
            ),
          ),
        ),
      );
    signal.throwIfAborted();
    const byHost = new Map<string, (typeof rows)[number]>();
    for (const row of rows) {
      byHost.set("dpl-" + row.id, row);
      if (row.id === row.activeId && aliases.has(row.slug)) {
        byHost.set(row.slug, row);
      }
    }
    const matches = targets.flatMap((target) => {
      const row = byHost.get(target.publicSlug);
      if (
        !row ||
        row.segment !== linkLayoutSegment(target.layout) ||
        !row.manifest.files[target.path]
      ) {
        return [];
      }
      return [{ target, row }];
    });
    if (!matches.length) {
      return deployments;
    }
    const policies = await set(
      readHostedSitePolicies$,
      [
        ...new Set(
          matches.map(({ row }) => {
            return row.siteId;
          }),
        ),
      ],
      signal,
    );
    const allowed = await set(readableSiteIds$, policies, args.userId, signal);
    const bySite = new Map(
      policies.map((policy) => {
        return [policy.site.id, policy];
      }),
    );
    for (const { target, row } of matches) {
      const policy = bySite.get(row.siteId);
      if (
        !policy ||
        row.manifest.siteId !== row.siteId ||
        !allowed.has(row.siteId)
      ) {
        return badRequestMessage(
          "Hosted site reference is not available to the current user",
        );
      }
      deployments.set(target, {
        manifest: row.manifest,
        r2Prefix: row.r2Prefix,
        policy,
      });
    }
    return deployments;
  },
);

const resolveHostedSiteReferenceUrl$ = command(
  async (
    { get, set },
    args: {
      readonly hostedBucket: string;
      readonly userId: string;
      readonly hostedTarget: HostedSiteUrlTarget;
      readonly deployment: HostedSiteDeploymentTarget;
    },
    signal: AbortSignal,
  ) => {
    const { deployment } = args;
    const grant = await set(
      createHostedSiteDownloadGrant$,
      {
        manifest: deployment.manifest,
        prefix: deployment.r2Prefix,
        viewerId: args.userId,
        authorizedPolicy: deployment.policy,
      },
      signal,
    );
    if (grant) {
      const controlledUrl = new URL(grant.url);
      controlledUrl.searchParams.set("path", args.hostedTarget.path);
      return controlledUrl.href;
    }
    const presigned = await get(
      generateHostedSitesPresignedGetUrl(
        args.hostedBucket,
        `${deployment.r2Prefix}${args.hostedTarget.path}`,
      ),
    );
    signal.throwIfAborted();
    return presigned;
  },
);

export const resolveProviderReferenceUrls$ = command(
  async (
    { get, set },
    args: ProviderReferenceUrlsArgs,
    signal: AbortSignal,
  ): Promise<readonly string[] | ReturnType<typeof badRequestMessage>> => {
    const urls = [...new Set(args.urls)];
    const resolved = new Map<string, string>();
    const references = new Map<string, string>();
    const hosted = new Map<string, HostedSiteUrlTarget>();
    const hostedBucket = env("R2_HOSTED_SITES_BUCKET_NAME");
    // Short references, object metadata and public signatures use storage only.
    for (const url of urls) {
      const reference = await set(resolveArtifactFileReference$, url, signal);
      if (reference) {
        references.set(url, reference.id);
        continue;
      }
      const key = await set(
        resolveOwnedPublicArtifactKey$,
        { userId: args.userId, url },
        signal,
      );
      if (key) {
        resolved.set(
          url,
          await get(
            generatePresignedGetUrl(
              env("R2_USER_ARTIFACTS_BUCKET_NAME"),
              key,
              undefined,
              true,
            ),
          ),
        );
        signal.throwIfAborted();
        continue;
      }
      const target = hostedBucket && hostedSiteUrlTarget(url);
      if (target) {
        hosted.set(url, target);
      } else {
        resolved.set(url, url);
      }
    }
    signal.throwIfAborted();
    const ids = [...new Set(references.values())];
    const records = await set(privateArtifactRecords$, ids, signal);
    const privateFiles = new Map<string, ArtifactPreviewUrlTarget>();
    const byId = new Map<string, string>();
    for (const id of ids) {
      const stored = await set(
        resolveStoredUpload$,
        {
          id,
          userId: args.userId,
          orgId: args.orgId,
          resolvePrivateUrl: false,
        },
        records.get(id.toLowerCase()) ?? null,
        signal,
      );
      if (!stored) {
        return badRequestMessage(
          "Artifact reference is not available to the current user and organization",
        );
      }
      const { object } = stored;
      if (object.isPrivate) {
        privateFiles.set(id, object);
      } else {
        byId.set(
          id,
          await get(
            generatePresignedGetUrl(object.bucket, object.key, undefined, true),
          ),
        );
        signal.throwIfAborted();
      }
    }
    const signed = await set(
      resolveArtifactPreviewUrls$,
      { targets: [...privateFiles.values()], signingDate: nowDate() },
      signal,
    );
    for (const [id, file] of privateFiles) {
      const preview = signed.get(artifactPreviewUrlKey(file));
      if (!preview) {
        throw new Error("Private artifact preview URL was not resolved");
      }
      byId.set(id, preview.url);
    }
    for (const [url, id] of references) {
      resolved.set(url, byId.get(id)!);
    }
    if (hostedBucket && hosted.size) {
      const deployments = await set(
        hostedReferenceDeployments$,
        [...hosted.values()],
        args,
        signal,
      );
      if ("status" in deployments) {
        return deployments;
      }
      for (const [url, target] of hosted) {
        const deployment = deployments.get(target);
        resolved.set(
          url,
          deployment
            ? await set(
                resolveHostedSiteReferenceUrl$,
                {
                  hostedBucket,
                  hostedTarget: target,
                  deployment,
                  userId: args.userId,
                },
                signal,
              )
            : url,
        );
      }
    }
    signal.throwIfAborted();
    return args.urls.map((url) => {
      return resolved.get(url)!;
    });
  },
);
