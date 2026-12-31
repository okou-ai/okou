import { artifactMutation } from "./artifact-mutation";
import { notifyArtifactCatalogChanged$ } from "./artifact-catalog.service";
import type { ArtifactShareRole } from "@okouai/api-contracts/contracts/artifact-access";
import {
  audienceRoleChanges,
  currentAudienceRole,
} from "./artifact-editor-access";
import { createHash } from "node:crypto";
import { command } from "ccstate";
import { and, desc, eq, exists, inArray, isNull, sql } from "drizzle-orm";
import type {
  HostedSiteAccessDecision,
  HostedSiteVisibility,
} from "@okouai/api-contracts/contracts/hosted-site-access";
import {
  CURRENT_LINK_LAYOUT,
  linkLayoutSegment,
} from "@okouai/api-contracts/contracts/link-layout";
import { artifacts, presentationArtifacts } from "@okouai/db/schema/artifact";
import { readArtifactViewerGrants$ } from "./artifact-email-invitations.service";
import { hostedSites, hostedDeployments } from "@okouai/db/runtime/hosted-site";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import {
  matchesChannelSharingPolicy,
  type ChannelSharingPolicy,
} from "./artifact-channel-policy";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { clerk$, isClerkResourceNotFound } from "../external/clerk";
import { settle } from "../utils";
import {
  hostedSiteDirectArtifact,
  hostedSiteDirectArtifactJoin,
  hostedSitePresentationArtifact,
  hostedSitePresentationArtifactJoin,
} from "./hosted-site-artifact.service";

type Owner = {
  readonly userId: string;
  readonly orgId: string;
  readonly siteId: string;
  /** Publication preparation establishes the policy before serving any bytes. */
  readonly preparing?: boolean;
};

function deterministicRevisionUuid(seed: string): string {
  const bytes = createHash("sha256").update(seed).digest().subarray(0, 16);
  bytes[6] = (bytes[6]! & 0x0f) | 0x40;
  bytes[8] = (bytes[8]! & 0x3f) | 0x80;
  const hex = bytes.toString("hex");
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

function sitePolicyRevision(
  siteId: string,
  sourceId: string,
  visibility: HostedSiteVisibility,
  xmin: string,
): string {
  return deterministicRevisionUuid(
    `hosted-site-visibility-v2:${siteId}:${sourceId}:${visibility}:${xmin}`,
  );
}

export function sitePolicyColumns() {
  return {
    directArtifactId: hostedSiteDirectArtifact.id,
    directVisibility: hostedSiteDirectArtifact.visibility,
    directTitle: hostedSiteDirectArtifact.title,
    directAuthorUserId: hostedSiteDirectArtifact.authorUserId,
    directXmin: sql`"hosted_site_direct_artifact"."xmin"::text`.mapWith(
      nullableDriverValueDecoder(pgTextDecoder),
    ),
    presentationArtifactId: hostedSitePresentationArtifact.id,
    presentationVisibility: hostedSitePresentationArtifact.visibility,
    presentationTitle: hostedSitePresentationArtifact.title,
    presentationAuthorUserId: hostedSitePresentationArtifact.authorUserId,
    presentationXmin:
      sql`"hosted_site_presentation_artifact"."xmin"::text`.mapWith(
        nullableDriverValueDecoder(pgTextDecoder),
      ),
  };
}

export function resolveSitePolicyRow(row: {
  readonly site: typeof hostedSites.$inferSelect;
  readonly directArtifactId: string | null;
  readonly directVisibility: HostedSiteVisibility | null;
  readonly directTitle: string | null;
  readonly directAuthorUserId: string | null;
  readonly directXmin: string | null;
  readonly presentationArtifactId: string | null;
  readonly presentationVisibility: HostedSiteVisibility | null;
  readonly presentationTitle: string | null;
  readonly presentationAuthorUserId: string | null;
  readonly presentationXmin: string | null;
}) {
  const bannerTitle =
    (row.directAuthorUserId === row.site.userId ? row.directTitle : null) ??
    (row.presentationAuthorUserId === row.site.userId
      ? row.presentationTitle
      : null) ??
    row.site.slug;
  const artifactId = row.directArtifactId ?? row.presentationArtifactId;
  const visibility = row.directArtifactId
    ? row.directVisibility
    : row.presentationVisibility;
  const xmin = row.directArtifactId ? row.directXmin : row.presentationXmin;
  if (artifactId && visibility && xmin) {
    return {
      site: row.site,
      artifactId,
      visibility,
      revision: sitePolicyRevision(row.site.id, artifactId, visibility, xmin),
      rawXmin: xmin,
      bannerTitle,
    };
  }
  return {
    site: row.site,
    artifactId: null,
    visibility: "public" as const,
    revision: null,
    rawXmin: null,
    bannerTitle,
  };
}

export const isClerkOrgMember$ = command(
  async (
    { get },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly verifyOrgId?: boolean;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const membership = await settle(
      get(clerk$).organizations.getOrganizationMembershipList(
        { organizationId: args.orgId, userId: [args.userId], limit: 1 },
        undefined,
        signal,
      ),
      signal,
    );
    if (!membership.ok) {
      if (isClerkResourceNotFound(membership.error)) {
        return false;
      }
      throw membership.error;
    }
    return membership.value.data.some((member) => {
      return (
        (!args.verifyOrgId || member.organization.id === args.orgId) &&
        member.publicUserData?.userId === args.userId
      );
    });
  },
);

const loadSitePolicies$ = command(
  async (
    { get },
    args: {
      readonly where: ReturnType<typeof and>;
      readonly fallback: "preparing" | "unpublished" | "none";
    },
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const rows = await db
      .select({ site: hostedSites, ...sitePolicyColumns() })
      .from(hostedSites)
      .leftJoin(
        presentationArtifacts,
        eq(presentationArtifacts.hostedSiteId, hostedSites.id),
      )
      .leftJoin(
        hostedSiteDirectArtifact,
        hostedSiteDirectArtifactJoin({ activeOnly: true }),
      )
      .leftJoin(
        hostedSitePresentationArtifact,
        hostedSitePresentationArtifactJoin({ activeOnly: true }),
      )
      .where(args.where);
    signal.throwIfAborted();
    const policies = rows.map(resolveSitePolicyRow);
    if (args.fallback === "none") {
      return policies;
    }
    // A deployment can carry prepared visibility before its catalog row exists.
    const ids = policies.flatMap(({ artifactId, site }) => {
      return !artifactId &&
        (args.fallback === "preparing" || site.activeDeploymentId === null)
        ? [site.id]
        : [];
    });
    if (!ids.length) {
      return policies;
    }
    const d = hostedDeployments;
    const deployments = await db
      .selectDistinctOn([d.siteId], {
        siteId: d.siteId,
        id: d.id,
        manifest: d.manifest,
        xmin: sql`"hosted_deployments"."xmin"::text`.mapWith(pgTextDecoder),
      })
      .from(d)
      .where(
        and(
          inArray(d.siteId, ids),
          args.fallback === "preparing"
            ? sql`${d.manifest} ? 'visibility'`
            : undefined,
        ),
      )
      .orderBy(d.siteId, desc(d.createdAt));
    signal.throwIfAborted();
    const latest = new Map(
      deployments.map((row) => {
        return [row.siteId, row];
      }),
    );
    return policies.map((policy) => {
      const deployment = latest.get(policy.site.id);
      const visibility = deployment?.manifest.visibility;
      if (!deployment || !visibility) {
        return policy;
      }
      return {
        ...policy,
        visibility,
        rawXmin: deployment.xmin,
        revision: sitePolicyRevision(
          policy.site.id,
          deployment.id,
          visibility,
          deployment.xmin,
        ),
      };
    });
  },
);

export const readHostedSitePolicies$ = command(
  ({ set }, ids: readonly string[], signal: AbortSignal) => {
    return set(
      loadSitePolicies$,
      {
        where: and(inArray(hostedSites.id, ids), isNull(hostedSites.deletedAt)),
        fallback: "unpublished",
      },
      signal,
    );
  },
);

export const readHostedSitePolicy$ = command(
  async ({ set }, siteId: string, signal: AbortSignal) => {
    const [policy] = await set(readHostedSitePolicies$, [siteId], signal);
    if (!policy) {
      return null;
    }
    return {
      site: policy.site,
      artifactId: policy.artifactId,
      visibility: policy.visibility,
      revision: policy.revision,
      bannerTitle: policy.bannerTitle,
    };
  },
);

export type SitePolicy = Awaited<
  ReturnType<typeof readHostedSitePolicy$.write>
>;

/** Evaluate the policy snapshots already read for this admission. */
export const readableSiteIds$ = command(
  async (
    { set },
    policies: readonly NonNullable<SitePolicy>[],
    userId: string,
    signal: AbortSignal,
  ) => {
    const granted = await set(
      readArtifactViewerGrants$,
      policies.flatMap((policy) => {
        return policy.visibility !== "public" &&
          policy.site.userId !== userId &&
          policy.artifactId
          ? [{ artifactId: policy.artifactId, orgId: policy.site.orgId }]
          : [];
      }),
      userId,
      signal,
    );
    const allowed = new Set<string>();
    const byOrg = new Map<string, string[]>();
    for (const policy of policies) {
      const { site, artifactId, visibility } = policy;
      if (
        visibility === "public" ||
        site.userId === userId ||
        (artifactId && granted.has(artifactId))
      ) {
        allowed.add(site.id);
      } else if (visibility === "organization") {
        const ids = byOrg.get(site.orgId) ?? [];
        ids.push(site.id);
        byOrg.set(site.orgId, ids);
      }
    }
    await Promise.all(
      [...byOrg].map(async ([orgId, ids]) => {
        if (await set(isClerkOrgMember$, { orgId, userId }, signal)) {
          for (const id of ids) {
            allowed.add(id);
          }
        }
      }),
    );
    signal.throwIfAborted();
    return allowed;
  },
);

export const checkHostedSitePolicyAccess$ = command(
  async (
    { set },
    policy: SitePolicy,
    userId: string | undefined,
    signal: AbortSignal,
  ): Promise<HostedSiteAccessDecision> => {
    if (!policy) {
      return { allowed: false, decision: "deny" };
    }
    if (policy.visibility === "public") {
      return { allowed: true, decision: "allow" };
    }
    if (!userId) {
      return { allowed: false, decision: "authenticate" };
    }
    const allowed = await set(readableSiteIds$, [policy], userId, signal);
    return allowed.has(policy.site.id)
      ? { allowed: true, decision: "allow" }
      : { allowed: false, decision: "deny" };
  },
);

export const checkHostedSiteAccess$ = command(
  async (
    { set },
    args: { readonly siteId: string; readonly userId?: string },
    signal: AbortSignal,
  ) => {
    const policy = await set(readHostedSitePolicy$, args.siteId, signal);
    return set(checkHostedSitePolicyAccess$, policy, args.userId, signal);
  },
);

function manageableSiteCondition(owner: Owner) {
  return and(
    eq(hostedSites.id, owner.siteId),
    eq(hostedSites.userId, owner.userId),
    eq(hostedSites.orgId, owner.orgId),
    // Legacy-domain publications remain public and cannot change visibility.
    eq(hostedSites.linkLayoutSegment, linkLayoutSegment(CURRENT_LINK_LAYOUT)),
    isNull(hostedSites.deletedAt),
  );
}

function publishedDeployment() {
  return and(
    eq(hostedDeployments.id, hostedSites.activeDeploymentId),
    eq(hostedDeployments.siteId, hostedSites.id),
    eq(hostedDeployments.status, "ready"),
    sql`NOT (${hostedDeployments.manifest} ? 'access')`,
  );
}

export const readManageableSitePolicy$ = command(
  async ({ get, set }, owner: Owner, signal: AbortSignal) => {
    const database = get(db$);
    const [policy] = await set(
      loadSitePolicies$,
      {
        where: and(
          manageableSiteCondition(owner),
          owner.preparing
            ? undefined
            : exists(
                database
                  .select({ id: hostedDeployments.id })
                  .from(hostedDeployments)
                  .where(publishedDeployment()),
              ),
        ),
        fallback: owner.preparing ? "preparing" : "none",
      },
      signal,
    );
    if (!policy) {
      return null;
    }
    return {
      siteId: policy.site.id,
      bannerTitle: policy.bannerTitle,
      artifactId: policy.artifactId,
      visibility: policy.visibility,
      revision: policy.revision,
      rawXmin: policy.rawXmin,
    };
  },
);

export const getHostedSiteVisibility$ = command(
  async ({ set }, owner: Owner, signal: AbortSignal) => {
    const policy = await set(readManageableSitePolicy$, owner, signal);
    if (!policy) {
      return null;
    }
    return {
      siteId: policy.siteId,
      visibility: policy.visibility,
      revision: policy.revision,
    };
  },
);

export const updateHostedSiteVisibility$ = command(
  async (
    { set },
    args: Owner & {
      readonly visibility: HostedSiteVisibility;
      readonly expectedVisibility?: HostedSiteVisibility;
      readonly expectedRevision: string | null;
      readonly audienceRole?: ArtifactShareRole;
      readonly expectedPolicy?: ChannelSharingPolicy;
    },
    signal: AbortSignal,
  ) => {
    const current = await set(readManageableSitePolicy$, args, signal);
    if (!current) {
      return { status: "not_found" as const };
    }
    if (current.revision !== args.expectedRevision) {
      return { status: "conflict" as const };
    }
    if (!current.artifactId) {
      return { status: "not_found" as const };
    }
    const database = set(writeDb$);
    const [changed] = await database
      .update(artifacts)
      .set({
        ...audienceRoleChanges(args.visibility, args.audienceRole),
        updatedAt: nowDate(),
      })
      .where(
        and(
          eq(artifacts.id, current.artifactId),
          args.expectedVisibility &&
            eq(artifacts.visibility, args.expectedVisibility),
          args.expectedPolicy &&
            matchesChannelSharingPolicy(args.expectedPolicy),
          isNull(artifacts.deletedAt),
          current.rawXmin !== null
            ? sql`"artifacts"."xmin"::text = ${current.rawXmin}`
            : undefined,
        ),
      )
      .returning({
        artifactId: artifacts.id,
        authorUserId: artifacts.authorUserId,
        orgId: artifacts.orgId,
        chatThreadId: artifacts.chatThreadId,
        streamSeq: artifactMutation(),
        id: artifacts.id,
        visibility: artifacts.visibility,
        role: currentAudienceRole(),
        xmin: sql`"artifacts"."xmin"::text`.mapWith(pgTextDecoder),
      });
    signal.throwIfAborted();
    if (!changed) {
      return { status: "conflict" as const };
    }
    await set(notifyArtifactCatalogChanged$, {
      ...changed,
      id: changed.artifactId,
    });
    signal.throwIfAborted();
    return {
      status: "ok" as const,
      body: {
        siteId: args.siteId,
        visibility: changed.visibility,
        audienceRole: changed.role,
        revision: sitePolicyRevision(
          args.siteId,
          changed.id,
          changed.visibility,
          changed.xmin,
        ),
      },
    };
  },
);

export const prepareHostedSiteVisibility$ = command(
  async (
    { set },
    args: Owner & {
      readonly deploymentId?: string;
      readonly visibility?: HostedSiteVisibility;
      readonly unpublished: boolean;
    },
    signal: AbortSignal,
  ) => {
    const owner = { ...args, preparing: true };
    const current = await set(readManageableSitePolicy$, owner, signal);
    if (!current) {
      throw new Error("Allocated hosted site is no longer available");
    }
    // Site already has an active `artifacts` row: update it directly when
    // explicit visibility is requested, or keep its existing visibility.
    if (current.artifactId) {
      if (args.visibility === undefined) {
        return { status: "ok" as const, visibility: current.visibility };
      }
      const updated = await set(
        updateHostedSiteVisibility$,
        {
          ...owner,
          visibility: args.visibility,
          expectedRevision: current.revision,
        },
        signal,
      );
      if (updated.status !== "ok") {
        return {
          status: "conflict" as const,
          message:
            "Website visibility changed; retry publishing after checking its current policy",
        };
      }
      return { status: "ok" as const, visibility: updated.body.visibility };
    }

    // Site has no active `artifacts` row yet (new site or redeploying deleted
    // site). Record the effective visibility on the uploading deployment
    // manifest so completion creates the `artifacts` row with it atomically.
    const nextVisibility: HostedSiteVisibility =
      args.visibility ??
      (current.revision !== null
        ? current.visibility
        : args.unpublished
          ? "private"
          : current.visibility);

    if (args.deploymentId) {
      await set(writeDb$)
        .update(hostedDeployments)
        .set({
          manifest: sql`jsonb_set(${hostedDeployments.manifest}, '{visibility}', to_jsonb(${nextVisibility}::text), true)`,
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(hostedDeployments.id, args.deploymentId),
            eq(hostedDeployments.siteId, args.siteId),
          ),
        );
      signal.throwIfAborted();
    }
    return { status: "ok" as const, visibility: nextVisibility };
  },
);
