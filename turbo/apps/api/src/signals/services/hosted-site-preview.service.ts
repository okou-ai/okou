import { createHostedSitePreviewGrant$ } from "./private-hosted-preview.service";
import { readArtifactDeliveryRecord$ } from "./artifact-delivery.service";
import { artifactEditorAccess } from "./artifact-editor-access";
import {
  authorizedSharedThreadHostedSnapshot$,
  resolveSharedThreadHostedPreview$,
} from "./shared-thread-artifacts.service";
import { command } from "ccstate";
import { uuid } from "zod";
import { and, eq, inArray, isNull, or } from "drizzle-orm";
import { hostedDeployments, hostedSites } from "@okouai/db/runtime/hosted-site";
import { artifacts, presentationArtifacts } from "@okouai/db/schema/artifact";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { nowDate } from "../../lib/time";
import { resolveHostedPreviewCover$ } from "./hosted-preview.service";
import { resolveArtifactPreviewUrl$ } from "./artifact-preview-url.service";
import { db$ } from "../external/db";
import {
  checkHostedSitePolicyAccess$,
  readHostedSitePolicy$,
} from "./hosted-site-access.service";

interface HostedSitePreviewArgs {
  readonly publicSlug: string;
  readonly hostname: string;
  readonly userId: string;
}

const readableHostedSite$ = command(
  async ({ get, set }, args: HostedSitePreviewArgs, signal: AbortSignal) => {
    const expected = new URL(hostedLinkOrigin("current", args.publicSlug));
    if (expected.hostname !== args.hostname.toLowerCase()) {
      return null;
    }
    const delivery = await set(
      readArtifactDeliveryRecord$,
      {
        layout: "current",
        kind: "html",
        alias: args.publicSlug,
      },
      signal,
    );
    if (delivery?.kind === "thread-resource") {
      return { kind: "snapshot" as const, record: delivery };
    }
    if (delivery && delivery.kind !== "legacy-site") {
      return null;
    }
    // Ordinary site and deployment URLs also cover publications predating the
    // delivery registry, as in the canonical hosted-site files resolver.
    const parsedDeployment = uuid().safeParse(
      args.publicSlug.startsWith("dpl-") ? args.publicSlug.slice(4) : null,
    );
    const deploymentId = parsedDeployment.success
      ? parsedDeployment.data
      : undefined;
    const [row] = await get(db$)
      .select({ site: hostedSites, deployment: hostedDeployments })
      .from(hostedSites)
      .innerJoin(
        hostedDeployments,
        eq(hostedDeployments.siteId, hostedSites.id),
      )
      .where(
        and(
          eq(hostedSites.linkLayoutSegment, "okou"),
          isNull(hostedSites.deletedAt),
          eq(hostedDeployments.status, "ready"),
          deploymentId
            ? eq(hostedDeployments.id, deploymentId)
            : and(
                eq(hostedSites.publicSlug, args.publicSlug),
                eq(hostedDeployments.id, hostedSites.activeDeploymentId),
              ),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row || row.deployment.manifest.access !== undefined) {
      return null;
    }
    const policy = await set(readHostedSitePolicy$, row.site.id, signal);
    if (!policy) {
      return null;
    }
    if (policy.visibility !== "public") {
      const access = await set(
        checkHostedSitePolicyAccess$,
        policy,
        args.userId,
        signal,
      );
      if (!access.allowed) {
        return null;
      }
    }
    return { kind: "publication" as const, row, policy, expected };
  },
);

export const readableHostedSiteMetadata$ = command(
  async ({ set }, args: HostedSitePreviewArgs, signal: AbortSignal) => {
    const source = await set(readableHostedSite$, args, signal);
    if (!source) {
      return null;
    }
    if (source.kind === "snapshot") {
      const snapshot = await set(
        authorizedSharedThreadHostedSnapshot$,
        {
          record: source.record,
          viewerId: args.userId,
        },
        signal,
      );
      return snapshot
        ? { filename: args.publicSlug + ".html", artifactKind: "hosted-site" }
        : null;
    }
    const deployment = source.row.deployment;
    return {
      filename: (deployment.manifest.title ?? args.publicSlug) + ".html",
      title: source.policy.bannerTitle,
      artifactKind: deployment.manifest.artifactKind ?? "hosted-site",
      size: deployment.sizeBytes,
    };
  },
);

const buildHostedSitePreview$ = command(
  async (
    { set },
    args: {
      readonly row: {
        readonly site: typeof hostedSites.$inferSelect;
        readonly deployment: typeof hostedDeployments.$inferSelect;
      };
      readonly policy: NonNullable<
        Awaited<ReturnType<typeof readHostedSitePolicy$.write>>
      >;
      readonly expected: URL;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const { row, policy, expected } = args;
    const cover = await set(
      resolveHostedPreviewCover$,
      {
        deploymentId: row.deployment.id,
        preview: row.deployment.manifest.preview,
        userId: row.deployment.userId,
        orgId: row.deployment.orgId,
        mismatchMessage: "Website cover belongs to another publication owner",
      },
      signal,
    );
    const image = cover
      ? await set(
          resolveArtifactPreviewUrl$,
          { bucket: cover.bucket, key: cover.key, signingDate: nowDate() },
          signal,
        )
      : null;
    const target =
      policy.visibility === "public" && row.site.userId !== args.userId
        ? {
            url: expected.href,
            expiresAt: null,
          }
        : await set(
            createHostedSitePreviewGrant$,
            {
              siteId: row.site.id,
              deploymentId: row.deployment.id,
              prefix: row.deployment.r2Prefix,
              revision: policy.revision,
              ...(row.deployment.manifest.immutableContent === true
                ? { immutableContent: true as const }
                : {}),
            },
            signal,
          );
    return {
      ...target,
      ...(image ? { previewImageUrl: image.url } : {}),
    };
  },
);

export const resolveHostedSitePreview$ = command(
  async ({ set }, args: HostedSitePreviewArgs, signal: AbortSignal) => {
    const source = await set(readableHostedSite$, args, signal);
    if (!source) {
      return null;
    }
    if (source.kind === "snapshot") {
      return await set(
        resolveSharedThreadHostedPreview$,
        {
          publicSlug: args.publicSlug,
          viewerId: args.userId,
          record: source.record,
        },
        signal,
      );
    }
    return await set(
      buildHostedSitePreview$,
      {
        row: source.row,
        policy: source.policy,
        expected: source.expected,
        userId: args.userId,
      },
      signal,
    );
  },
);

export const resolveArtifactSitePreview$ = command(
  async (
    { get, set },
    args: {
      readonly artifactId: string;
      readonly orgId: string;
      readonly userId: string;
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const [artifact] = await db
      .select({
        kind: artifacts.kind,
        entityId: artifacts.entityId,
      })
      .from(artifacts)
      .where(
        and(
          eq(artifacts.id, args.artifactId),
          inArray(artifacts.kind, ["hosted-site", "presentation"]),
          or(
            and(
              eq(artifacts.orgId, args.orgId),
              eq(artifacts.authorUserId, args.userId),
            ),
            artifactEditorAccess(args, true),
          ),
          isNull(artifacts.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!artifact) {
      return null;
    }
    let siteId: string | undefined =
      artifact.kind === "hosted-site" ? artifact.entityId : undefined;
    if (artifact.kind === "presentation") {
      const [presentation] = await db
        .select({ hostedSiteId: presentationArtifacts.hostedSiteId })
        .from(presentationArtifacts)
        .where(eq(presentationArtifacts.id, artifact.entityId))
        .limit(1);
      signal.throwIfAborted();
      siteId = presentation?.hostedSiteId ?? undefined;
    }
    if (!siteId) {
      return null;
    }
    const [row] = await db
      .select({ site: hostedSites, deployment: hostedDeployments })
      .from(hostedSites)
      .innerJoin(
        hostedDeployments,
        eq(hostedDeployments.id, hostedSites.activeDeploymentId),
      )
      .where(
        and(
          eq(hostedSites.id, siteId),
          eq(hostedSites.linkLayoutSegment, "okou"),
          isNull(hostedSites.deletedAt),
          eq(hostedDeployments.status, "ready"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row || row.deployment.manifest.access !== undefined) {
      return null;
    }
    const policy = await set(readHostedSitePolicy$, row.site.id, signal);
    if (!policy) {
      return null;
    }
    if (policy.visibility !== "public") {
      const access = await set(
        checkHostedSitePolicyAccess$,
        policy,
        args.userId,
        signal,
      );
      if (!access.allowed) {
        return null;
      }
    }
    const expected = new URL(hostedLinkOrigin("current", row.site.publicSlug));
    return await set(
      buildHostedSitePreview$,
      { row, policy, expected, userId: args.userId },
      signal,
    );
  },
);
