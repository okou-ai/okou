import { createHostedSitePreviewGrant$ } from "./private-hosted-preview.service";
import { readArtifactDeliveryRecord$ } from "./artifact-delivery.service";
import {
  authorizedSharedThreadHostedSnapshot$,
  resolveSharedThreadHostedPreview$,
} from "./shared-thread-artifacts.service";
import { command } from "ccstate";
import { uuid } from "zod";
import { and, eq, isNull } from "drizzle-orm";
import { hostedDeployments, hostedSites } from "@okouai/db/runtime/hosted-site";
import { presentationArtifacts } from "@okouai/db/schema/artifact";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { nowDate } from "../../lib/time";
import {
  hostedSiteDirectArtifact,
  hostedSiteDirectArtifactJoin,
  hostedSitePresentationArtifact,
  hostedSitePresentationArtifactJoin,
} from "./hosted-site-artifact.service";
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
      .select({
        site: hostedSites,
        deployment: hostedDeployments,
        directArtifactId: hostedSiteDirectArtifact.id,
        presentationArtifactId: hostedSitePresentationArtifact.id,
      })
      .from(hostedSites)
      .innerJoin(
        hostedDeployments,
        eq(hostedDeployments.siteId, hostedSites.id),
      )
      .leftJoin(
        hostedSiteDirectArtifact,
        hostedSiteDirectArtifactJoin({ activeOnly: true }),
      )
      .leftJoin(
        presentationArtifacts,
        eq(presentationArtifacts.hostedSiteId, hostedSites.id),
      )
      .leftJoin(
        hostedSitePresentationArtifact,
        hostedSitePresentationArtifactJoin({ activeOnly: true }),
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
    return {
      kind: "publication" as const,
      row,
      policy,
      expected,
      immutableDeployment: deploymentId !== undefined,
    };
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
      artifactKind: deployment.manifest.artifactKind ?? "hosted-site",
      size: deployment.sizeBytes,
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
    const { row, policy, expected } = source;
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
    const artifactId =
      !source.immutableDeployment &&
      (policy.visibility !== "public" || row.site.userId === args.userId)
        ? (row.directArtifactId ?? row.presentationArtifactId ?? undefined)
        : undefined;
    return {
      ...target,
      ...(image ? { previewImageUrl: image.url } : {}),
      ...(artifactId ? { artifactId } : {}),
    };
  },
);
