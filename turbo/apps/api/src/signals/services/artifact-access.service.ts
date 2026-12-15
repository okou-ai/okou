import {
  audienceRoleChanges,
  currentAudienceRole,
} from "./artifact-editor-access";
import { command } from "ccstate";
import {
  and,
  asc,
  eq,
  exists,
  inArray,
  isNull,
  ne,
  or,
  sql,
  type SQL,
} from "drizzle-orm";
import { boolean, object, string } from "zod";
import { parseRawRows } from "../../lib/db-raw-rows";
import {
  pgBooleanDecoder,
  pgIntegerDecoder,
} from "../../lib/db-structured-result";
import {
  artifactShareRoleSchema,
  type ArtifactEmailInvitation,
  type ArtifactAccessKind,
  type ArtifactShareAccount,
  type ArtifactShareRole,
  type ArtifactUserShareEntry,
  type ArtifactVisibilityResponse,
  type ArtifactVisibilityValue,
} from "@okouai/api-contracts/contracts/artifact-access";
import type { ArtifactCatalogKind } from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  ARTIFACT_KINDS,
  artifacts,
  imageArtifacts,
} from "@okouai/db/schema/artifact";
import {
  artifactEmailInvitations,
  artifactShares,
} from "@okouai/db/schema/artifact-share";
import {
  hostedDeployments,
  hostedSites,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";

import { env } from "../../lib/env";
import { hostedLinkOrigin } from "../../lib/link-layout";
import { legacyPrivateHostedDeploymentVersion } from "../../lib/hosted-publication";
import { nowDate } from "../../lib/time";
import artifactInvitationTemplate from "../../lib/artifact-invitation-template.json";
import hostedSiteInvitationTemplate from "../../lib/hosted-site-invitation-template.json";
import type { OutboundEmail } from "./email-common.service";
import { clerk$, isClerkResourceNotFound } from "../external/clerk";
import { findClerkUser } from "../external/clerk-users";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import {
  getHostedSiteVisibility$,
  updateHostedSiteVisibility$,
} from "./hosted-site-access.service";
import {
  matchesChannelSharingPolicy,
  type ChannelSharingPolicy,
} from "./artifact-channel-policy";
import { siteArtifactIdentityPredicate } from "./hosted-site-artifact.service";
import {
  resolveCatalogFileId$,
  resolveCatalogSiteId$,
} from "./artifact-file-share-access.service";
import {
  privateArtifactRecord$,
  resolvePrivateArtifactUrl$,
} from "./private-artifact-storage.service";

const UUID_PATTERN =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/iu;

interface OwnedArtifactOwner {
  readonly artifactId: string;
  readonly userId: string;
  readonly orgId: string;
}

type ResolvedArtifactAccessTarget =
  | {
      readonly artifactId: string;
      readonly kind: ArtifactAccessKind;
      readonly orgId: string;
      readonly userId: string;
      readonly targetKind: "site";
      readonly siteId: string;
      readonly publicSlug: string;
      readonly currentVisibility: ArtifactVisibilityValue;
      readonly audienceRole: ArtifactShareRole;
    }
  | {
      readonly artifactId: string;
      readonly kind: ArtifactAccessKind;
      readonly orgId: string;
      readonly userId: string;
      readonly targetKind: "file";
      readonly fileId: string;
      readonly currentVisibility: ArtifactVisibilityValue;
      readonly audienceRole: ArtifactShareRole;
    }
  | {
      readonly artifactId: string;
      readonly kind: ArtifactAccessKind;
      readonly orgId: string;
      readonly userId: string;
      readonly targetKind: "legacy-html-deployment";
      readonly deploymentId: string;
      readonly siteId: string;
      readonly ownerUrl: string;
      readonly deploymentVersion: number | null;
    };

function effectiveArtifactAccessKind(row: {
  readonly kind: ArtifactCatalogKind;
  readonly displayKind: ArtifactCatalogKind | null;
  readonly logicalKey: string;
}): ArtifactAccessKind {
  if (row.kind === "file" && row.logicalKey.startsWith("shared-thread:")) {
    return "shared-thread";
  }
  return row.displayKind ?? row.kind;
}

interface OwnedArtifactRow {
  readonly audienceRole: ArtifactShareRole;
  readonly id: string;
  readonly kind: ArtifactCatalogKind;
  readonly displayKind: ArtifactCatalogKind | null;
  readonly entityId: string;
  readonly logicalKey: string;
  readonly visibility: ArtifactVisibilityValue;
  readonly orgId: string;
  readonly authorUserId: string;
}

const OWNED_ARTIFACT_SELECTION = {
  audienceRole: currentAudienceRole(),
  id: artifacts.id,
  kind: artifacts.kind,
  displayKind: artifacts.displayKind,
  entityId: artifacts.entityId,
  logicalKey: artifacts.logicalKey,
  visibility: artifacts.visibility,
  orgId: artifacts.orgId,
  authorUserId: artifacts.authorUserId,
} as const;

const resolveSiteAccessTarget$ = command(
  async (
    { get, set },
    row: OwnedArtifactRow,
    kind: ArtifactAccessKind,
    signal: AbortSignal,
  ): Promise<ResolvedArtifactAccessTarget | null> => {
    let siteId = await set(
      resolveCatalogSiteId$,
      row.kind,
      row.entityId,
      signal,
    );
    if (!siteId && row.logicalKey.startsWith("site:")) {
      const candidate = row.logicalKey.slice("site:".length);
      if (UUID_PATTERN.test(candidate)) {
        siteId = candidate;
      }
    }
    if (!siteId) {
      return null;
    }
    const [site] = await get(db$)
      .select({ id: hostedSites.id, publicSlug: hostedSites.publicSlug })
      .from(hostedSites)
      .where(
        and(
          eq(hostedSites.id, siteId),
          eq(hostedSites.orgId, row.orgId),
          eq(hostedSites.userId, row.authorUserId),
          isNull(hostedSites.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return site
      ? {
          artifactId: row.id,
          kind,
          orgId: row.orgId,
          userId: row.authorUserId,
          targetKind: "site",
          siteId: site.id,
          publicSlug: site.publicSlug,
          currentVisibility: row.visibility,
          audienceRole: row.audienceRole,
        }
      : null;
  },
);

const resolveFileAccessTarget$ = command(
  async (
    { set },
    row: OwnedArtifactRow,
    kind: ArtifactAccessKind,
    signal: AbortSignal,
  ): Promise<ResolvedArtifactAccessTarget | null> => {
    if (row.logicalKey.startsWith("shared-thread:")) {
      return null;
    }
    const fileId = await set(
      resolveCatalogFileId$,
      row.kind,
      row.entityId,
      signal,
    );
    return fileId
      ? {
          artifactId: row.id,
          kind,
          orgId: row.orgId,
          userId: row.authorUserId,
          targetKind: "file",
          fileId,
          currentVisibility: row.visibility,
          audienceRole: row.audienceRole,
        }
      : null;
  },
);

const findOwnedArtifactBySiteId$ = command(
  async (
    { get },
    siteId: string,
    owner: { readonly userId: string; readonly orgId: string },
    signal: AbortSignal,
  ): Promise<OwnedArtifactRow | null> => {
    const [row] = await get(db$)
      .select(OWNED_ARTIFACT_SELECTION)
      .from(artifacts)
      .where(
        and(
          siteArtifactIdentityPredicate(siteId),
          eq(artifacts.orgId, owner.orgId),
          eq(artifacts.authorUserId, owner.userId),
          isNull(artifacts.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return row ?? null;
  },
);

/**
 * Bounded compatibility for already-released R1 mobile/CLI clients (Android
 * 0.69.0, iOS 0.74.0, CLI 10.45.0) that address `/api/artifacts/:id/...` using
 * canonical entity IDs (`files.id`, `hosted_sites.id`, `hosted_deployments.id`)
 * before R2 clients adopt `artifactId` from resolve responses.
 */
const findOwnedArtifactByEntityId$ = command(
  async (
    { get },
    args: OwnedArtifactOwner,
    signal: AbortSignal,
  ): Promise<OwnedArtifactRow | null> => {
    const db = get(db$);
    const ownedActive = and(
      eq(artifacts.orgId, args.orgId),
      eq(artifacts.authorUserId, args.userId),
      isNull(artifacts.deletedAt),
    );
    const [row] = await db
      .select({
        ...OWNED_ARTIFACT_SELECTION,
        priority: sql`0`.mapWith(pgIntegerDecoder).as("priority"),
      })
      .from(imageArtifacts)
      .innerJoin(
        artifacts,
        and(
          eq(artifacts.kind, "image"),
          eq(artifacts.entityId, imageArtifacts.id),
        ),
      )
      .where(and(eq(imageArtifacts.fileId, args.artifactId), ownedActive))
      .unionAll(
        db
          .select({
            ...OWNED_ARTIFACT_SELECTION,
            priority: sql`1`.mapWith(pgIntegerDecoder).as("priority"),
          })
          .from(artifacts)
          .where(
            and(siteArtifactIdentityPredicate(args.artifactId), ownedActive),
          ),
      )
      .unionAll(
        db
          .select({
            ...OWNED_ARTIFACT_SELECTION,
            priority: sql`2`.mapWith(pgIntegerDecoder).as("priority"),
          })
          .from(hostedDeployments)
          .innerJoin(
            artifacts,
            siteArtifactIdentityPredicate(hostedDeployments.siteId),
          )
          .where(
            and(
              eq(hostedDeployments.id, args.artifactId),
              eq(hostedDeployments.userId, args.userId),
              eq(hostedDeployments.orgId, args.orgId),
              eq(hostedDeployments.status, "ready"),
              ownedActive,
            ),
          ),
      )
      .orderBy(sql`"priority" ASC`)
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const { priority: _, ...owned } = row;
    return owned;
  },
);

const resolveLegacyHtmlDeploymentTarget$ = command(
  async (
    { get, set },
    args: OwnedArtifactOwner,
    signal: AbortSignal,
  ): Promise<ResolvedArtifactAccessTarget | null> => {
    const [row] = await get(db$)
      .select({
        id: privateHostedDeployments.id,
        siteId: privateHostedDeployments.siteId,
        artifactUrl: privateHostedDeployments.artifactUrl,
        manifest: privateHostedDeployments.manifest,
      })
      .from(privateHostedDeployments)
      .innerJoin(
        hostedSites,
        eq(hostedSites.id, privateHostedDeployments.siteId),
      )
      .where(
        and(
          eq(privateHostedDeployments.id, args.artifactId),
          eq(privateHostedDeployments.userId, args.userId),
          eq(privateHostedDeployments.orgId, args.orgId),
          eq(privateHostedDeployments.status, "ready"),
          isNull(hostedSites.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!row) {
      return null;
    }
    const artifact = await set(
      findOwnedArtifactBySiteId$,
      row.siteId,
      args,
      signal,
    );
    return {
      // Keep the legacy deployment's own UUID as artifactId so follow-up PATCH
      // requests stay isolated from the live site's `artifacts` visibility.
      artifactId: row.id,
      kind: artifact ? effectiveArtifactAccessKind(artifact) : "hosted-site",
      orgId: args.orgId,
      userId: args.userId,
      targetKind: "legacy-html-deployment",
      deploymentId: row.id,
      siteId: row.siteId,
      ownerUrl: new URL(row.artifactUrl, env("APP_URL")).href,
      deploymentVersion: legacyPrivateHostedDeploymentVersion(row.manifest),
    };
  },
);

/**
 * Resolve an owned artifact access target primarily by canonical `artifacts.id`,
 * with bounded entity-ID lookup for already-released R1 clients and read-only
 * isolation for historical `private_hosted_deployments`.
 */
export const resolveOwnedArtifactAccessTarget$ = command(
  async (
    { get, set },
    args: OwnedArtifactOwner,
    signal: AbortSignal,
  ): Promise<ResolvedArtifactAccessTarget | null> => {
    const [directRow] = await get(db$)
      .select(OWNED_ARTIFACT_SELECTION)
      .from(artifacts)
      .where(
        and(
          or(
            eq(artifacts.id, args.artifactId),
            and(
              inArray(artifacts.kind, ARTIFACT_KINDS),
              eq(artifacts.entityId, args.artifactId),
            ),
          ),
          eq(artifacts.orgId, args.orgId),
          eq(artifacts.authorUserId, args.userId),
          isNull(artifacts.deletedAt),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    const row =
      directRow ?? (await set(findOwnedArtifactByEntityId$, args, signal));
    if (!row) {
      return await set(resolveLegacyHtmlDeploymentTarget$, args, signal);
    }

    const kind = effectiveArtifactAccessKind(row);
    if (row.kind === "hosted-site" || row.kind === "presentation") {
      return await set(resolveSiteAccessTarget$, row, kind, signal);
    }
    if (row.kind === "file" || row.kind === "image") {
      return await set(resolveFileAccessTarget$, row, kind, signal);
    }
    return null;
  },
);

const resolveOrganizationSummary$ = command(
  async ({ get }, orgId: string, signal: AbortSignal) => {
    const result = await settle(
      get(clerk$).organizations.getOrganization(
        { organizationId: orgId },
        undefined,
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      if (isClerkResourceNotFound(result.error)) {
        return { id: orgId, name: orgId };
      }
      throw result.error;
    }
    return {
      id: orgId,
      name: result.value?.name || orgId,
    };
  },
);

const resolveUserDisplayNames$ = command(
  async ({ get }, userIds: readonly string[], signal: AbortSignal) => {
    const names = new Map<string, string | null>();
    if (userIds.length === 0) {
      return names;
    }
    const result = await settle(
      get(clerk$).users.getUserList(
        { userId: [...userIds], limit: Math.min(userIds.length, 100) },
        undefined,
        signal,
      ),
      signal,
    );
    if (!result.ok) {
      if (isClerkResourceNotFound(result.error)) {
        return names;
      }
      throw result.error;
    }
    for (const user of result.value.data) {
      const fullName =
        [user.firstName, user.lastName].filter(Boolean).join(" ") || null;
      names.set(user.id, fullName);
    }
    return names;
  },
);

function visibilityBody(
  resolved: ResolvedArtifactAccessTarget,
  visibility: ArtifactVisibilityValue,
  ownerUrl: string,
  organization: { readonly id: string; readonly name: string },
  audienceRole?: ArtifactShareRole,
): ArtifactVisibilityResponse {
  const sharedUrl = visibility === "private" ? null : ownerUrl;
  return {
    artifactId: resolved.artifactId,
    kind: resolved.kind,
    visibility,
    ...(audienceRole ? { audienceRole } : {}),
    ...(resolved.targetKind === "legacy-html-deployment"
      ? { deploymentVersion: resolved.deploymentVersion }
      : {}),
    ownerUrl,
    shareUrl: sharedUrl,
    shortUrl: sharedUrl,
    organization,
  };
}

const ownedReadyFile$ = command(
  async (
    { set },
    resolved: Extract<ResolvedArtifactAccessTarget, { targetKind: "file" }>,
    signal: AbortSignal,
  ) => {
    const file = await set(privateArtifactRecord$, resolved.fileId, signal);
    signal.throwIfAborted();
    return file &&
      file.userId === resolved.userId &&
      file.orgId === resolved.orgId &&
      file.isReady
      ? file
      : null;
  },
);

export const getArtifactVisibility$ = command(
  async (
    { set },
    args: OwnedArtifactOwner,
    signal: AbortSignal,
  ): Promise<ArtifactVisibilityResponse | null> => {
    const resolved = await set(resolveOwnedArtifactAccessTarget$, args, signal);
    if (!resolved) {
      return null;
    }

    if (resolved.targetKind === "site") {
      const [policy, organization] = await Promise.all([
        set(getHostedSiteVisibility$, resolved, signal),
        set(resolveOrganizationSummary$, resolved.orgId, signal),
      ]);
      signal.throwIfAborted();
      if (!policy) {
        return null;
      }
      const siteUrl = `${hostedLinkOrigin("current", resolved.publicSlug)}/`;
      return visibilityBody(
        resolved,
        policy.visibility,
        siteUrl,
        organization,
        resolved.audienceRole,
      );
    }

    if (resolved.targetKind === "legacy-html-deployment") {
      const organization = await set(
        resolveOrganizationSummary$,
        resolved.orgId,
        signal,
      );
      return visibilityBody(
        resolved,
        "private",
        resolved.ownerUrl,
        organization,
      );
    }

    const file = await set(ownedReadyFile$, resolved, signal);
    if (!file) {
      return null;
    }
    const [ownerUrl, organization] = await Promise.all([
      set(
        resolvePrivateArtifactUrl$,
        { id: file.id, filename: file.filename },
        signal,
      ),
      set(resolveOrganizationSummary$, resolved.orgId, signal),
    ]);
    signal.throwIfAborted();
    return visibilityBody(
      resolved,
      resolved.currentVisibility,
      ownerUrl,
      organization,
      resolved.audienceRole,
    );
  },
);

interface VisibilityUpdate {
  readonly visibility: ArtifactVisibilityValue;
  readonly expectedVisibility?: ArtifactVisibilityValue;
  readonly expectedPolicy?: ChannelSharingPolicy;
  readonly audienceRole?: ArtifactShareRole;
}

export const updateArtifactVisibility$ = command(
  async (
    { set },
    args: OwnedArtifactOwner & VisibilityUpdate,
    signal: AbortSignal,
  ): Promise<
    | { readonly status: "ok"; readonly body: ArtifactVisibilityResponse }
    | { readonly status: "not_found" }
    | { readonly status: "conflict" }
    | { readonly status: "bad_request"; readonly message: string }
  > => {
    const resolved = await set(resolveOwnedArtifactAccessTarget$, args, signal);
    if (!resolved) {
      return { status: "not_found" };
    }
    if (
      args.audienceRole &&
      (resolved.targetKind === "legacy-html-deployment" ||
        args.visibility === "private")
    ) {
      return {
        status: "bad_request",
        message: "This audience does not support roles",
      };
    }

    let visibility: ArtifactVisibilityValue;
    let url: string;
    let role: ArtifactShareRole | undefined;
    if (resolved.targetKind === "site") {
      const current = await set(getHostedSiteVisibility$, resolved, signal);
      if (!current) {
        return { status: "not_found" };
      }
      const updated = await set(
        updateHostedSiteVisibility$,
        {
          orgId: resolved.orgId,
          userId: resolved.userId,
          siteId: resolved.siteId,
          visibility: args.visibility,
          audienceRole: args.audienceRole,
          expectedVisibility: args.expectedVisibility,
          expectedPolicy: args.expectedPolicy,
          expectedRevision: current.revision,
        },
        signal,
      );
      if (updated.status !== "ok") {
        return { status: updated.status };
      }
      visibility = updated.body.visibility;
      url = `${hostedLinkOrigin("current", resolved.publicSlug)}/`;
      role = updated.body.audienceRole;
    } else if (resolved.targetKind === "legacy-html-deployment") {
      if (args.visibility !== "private") {
        return {
          status: "bad_request",
          message:
            "Hosted sites are managed from their live publication. Publish a new deployment to update visibility.",
        };
      }
      visibility = "private";
      url = resolved.ownerUrl;
    } else {
      const file = await set(ownedReadyFile$, resolved, signal);
      if (!file) {
        return { status: "not_found" };
      }
      const [changed] = await set(writeDb$)
        .update(artifacts)
        .set({
          ...audienceRoleChanges(args.visibility, args.audienceRole),
          updatedAt: nowDate(),
        })
        .where(
          and(
            eq(artifacts.id, resolved.artifactId),
            isNull(artifacts.deletedAt),
            args.expectedVisibility &&
              eq(artifacts.visibility, args.expectedVisibility),
            args.expectedPolicy &&
              matchesChannelSharingPolicy(args.expectedPolicy),
          ),
        )
        .returning({
          visibility: artifacts.visibility,
          role: currentAudienceRole(),
        });
      signal.throwIfAborted();
      if (!changed) {
        return {
          status:
            args.expectedVisibility || args.expectedPolicy
              ? "conflict"
              : "not_found",
        };
      }
      visibility = changed.visibility;
      role = changed.role;
      url = await set(
        resolvePrivateArtifactUrl$,
        { id: file.id, filename: file.filename },
        signal,
      );
      signal.throwIfAborted();
    }

    const organization = await set(
      resolveOrganizationSummary$,
      resolved.orgId,
      signal,
    );
    return {
      status: "ok",
      body: visibilityBody(resolved, visibility, url, organization, role),
    };
  },
);

export const listArtifactShares$ = command(
  async (
    { get, set },
    args: OwnedArtifactOwner,
    signal: AbortSignal,
  ): Promise<{
    shares: ArtifactUserShareEntry[];
    invitations: ArtifactEmailInvitation[];
  } | null> => {
    const resolved = await set(resolveOwnedArtifactAccessTarget$, args, signal);
    if (!resolved || resolved.targetKind === "legacy-html-deployment") {
      return null;
    }
    if (resolved.currentVisibility === "public") {
      return { shares: [], invitations: [] };
    }
    const userShares = await get(db$)
      .select({
        userId: artifactShares.userId,
        email: artifactShares.email,
        role: artifactShares.role,
      })
      .from(artifactShares)
      .where(
        and(
          eq(artifactShares.artifactId, resolved.artifactId),
          eq(artifactShares.orgId, resolved.orgId),
        ),
      )
      .orderBy(asc(artifactShares.createdAt), asc(artifactShares.userId));
    signal.throwIfAborted();

    const names = await set(
      resolveUserDisplayNames$,
      userShares.map((share) => {
        return share.userId;
      }),
      signal,
    );
    const workspaceMembers = new Set<string>();
    if (
      resolved.currentVisibility === "organization" &&
      resolved.audienceRole === "editor"
    ) {
      const ids = userShares.map((share) => {
        return share.userId;
      });
      for (let offset = 0; offset < ids.length; offset += 100) {
        const memberships = await get(
          clerk$,
        ).organizations.getOrganizationMembershipList(
          {
            organizationId: resolved.orgId,
            userId: ids.slice(offset, offset + 100),
            limit: 100,
          },
          undefined,
          signal,
        );
        signal.throwIfAborted();
        for (const member of memberships.data) {
          if (
            member.organization.id === resolved.orgId &&
            member.publicUserData
          ) {
            workspaceMembers.add(member.publicUserData.userId);
          }
        }
      }
    }
    const invitations = await get(db$)
      .select({
        invitationId: artifactEmailInvitations.id,
        email: artifactEmailInvitations.email,
        role: artifactEmailInvitations.role,
      })
      .from(artifactEmailInvitations)
      .where(
        and(
          eq(artifactEmailInvitations.artifactId, resolved.artifactId),
          eq(artifactEmailInvitations.orgId, resolved.orgId),
        ),
      )
      .orderBy(
        asc(artifactEmailInvitations.createdAt),
        asc(artifactEmailInvitations.id),
      );
    signal.throwIfAborted();
    return {
      shares: userShares.map((share) => {
        return {
          userId: share.userId,
          email: share.email,
          role: share.role,
          name: names.get(share.userId) ?? null,
          hasWorkspaceEditorAccess: workspaceMembers.has(share.userId),
        };
      }),
      invitations,
    };
  },
);

function deduplicateShareRecipients(
  recipientsToInvite: readonly ArtifactShareAccount[],
) {
  return [
    ...new Map(
      recipientsToInvite.map((recipient) => {
        return [recipient.userId, recipient] as const;
      }),
    ).values(),
  ].map(({ userId, email }) => {
    return { user_id: userId, email };
  });
}

function buildArtifactInvitationEmail(args: {
  readonly target: ResolvedArtifactAccessTarget;
  readonly email: string;
  readonly role: ArtifactShareRole;
  readonly inviterName: string;
  readonly resourceUrl: string;
}): OutboundEmail {
  const site = args.target.targetKind === "site";
  const canEdit = args.role === "editor" ? (true as const) : undefined;
  return {
    to: args.email,
    subject: canEdit
      ? site
        ? "You’re invited to edit a website on Okou"
        : "You’re invited to edit a file on Okou"
      : site
        ? hostedSiteInvitationTemplate.subject
        : artifactInvitationTemplate.subject,
    template: site
      ? {
          template: "hosted-site-invitation",
          props: {
            inviterName: args.inviterName,
            email: args.email,
            siteUrl: args.resourceUrl,
            ...(canEdit ? { canEdit } : {}),
          },
        }
      : {
          template: "artifact-invitation",
          props: {
            inviterName: args.inviterName,
            email: args.email,
            artifactUrl: args.resourceUrl,
            ...(canEdit ? { canEdit } : {}),
          },
        },
  };
}

interface ShareOptions {
  readonly role?: ArtifactShareRole;
  readonly expectedPolicy?: ChannelSharingPolicy;
}

function manageableNonPublicArtifactWhere(
  resolved: OwnedArtifactOwner,
  extra?: SQL,
) {
  return and(
    eq(artifacts.id, resolved.artifactId),
    eq(artifacts.orgId, resolved.orgId),
    eq(artifacts.authorUserId, resolved.userId),
    isNull(artifacts.deletedAt),
    ne(artifacts.visibility, "public"),
    extra,
  );
}

function invitationGrantsQuery(
  resolved: ResolvedArtifactAccessTarget,
  args: ShareOptions,
  recipients: ReturnType<typeof deduplicateShareRecipients>,
) {
  const allowed = manageableNonPublicArtifactWhere(
    resolved,
    args.expectedPolicy && matchesChannelSharingPolicy(args.expectedPolicy),
  );
  // Match the claim path's write order: consume pending invitations before publishing grants.
  return sql`WITH recipients AS (
      SELECT * FROM jsonb_to_recordset(${JSON.stringify(recipients)}::jsonb)
        AS r(user_id text, email text)
    ), cleared AS (
      DELETE FROM ${artifactEmailInvitations} AS pending
      USING ${artifacts}, recipients r
      WHERE pending.artifact_id = ${artifacts.id}
        AND pending.org_id = ${artifacts.orgId}
        AND pending.email = r.email
        AND ${allowed}
      RETURNING pending.email, pending.role
    ), granted AS (
      INSERT INTO ${artifactShares} (user_id, org_id, artifact_id, email, role)
      SELECT r.user_id, ${artifacts.orgId}, ${artifacts.id}, r.email,
        coalesce(${args.role ?? null}::varchar, cleared.role, 'viewer')
      FROM ${artifacts} CROSS JOIN recipients r
      LEFT JOIN cleared ON cleared.email = r.email
      WHERE ${allowed}
      ORDER BY r.user_id
      ON CONFLICT (user_id, org_id, artifact_id) DO UPDATE
        SET email = EXCLUDED.email, role = coalesce(${args.role ?? null}::varchar,
          CASE WHEN ${artifactShares.role} = 'editor' OR EXCLUDED.role = 'editor'
            THEN 'editor' ELSE 'viewer' END)
      RETURNING user_id, email, role, (xmax = 0) AS inserted
    )
    SELECT user_id, email, role, inserted FROM granted`;
}

const artifactInvitationContext$ = command(
  async (
    { get, set },
    resolved: Exclude<
      ResolvedArtifactAccessTarget,
      { targetKind: "legacy-html-deployment" }
    >,
    signal: AbortSignal,
  ) => {
    let resourceUrl: string;
    if (resolved.targetKind === "site") {
      resourceUrl = `${hostedLinkOrigin("current", resolved.publicSlug)}/`;
    } else {
      const file = await set(ownedReadyFile$, resolved, signal);
      if (!file) {
        return null;
      }
      resourceUrl = await set(
        resolvePrivateArtifactUrl$,
        { id: file.id, filename: file.filename },
        signal,
      );
    }

    const inviter = await findClerkUser(get(clerk$), resolved.userId, signal);
    const inviterName =
      [inviter?.firstName, inviter?.lastName].filter(Boolean).join(" ") ||
      "An Okou user";

    return { resourceUrl, inviterName };
  },
);

/** Resolve the owner and invitation link once, then grant access and return emails to fire-and-forget. */
export const addArtifactShares$ = command(
  async (
    { set },
    args: OwnedArtifactOwner &
      ShareOptions & { readonly recipients: readonly ArtifactShareAccount[] },
    signal: AbortSignal,
  ) => {
    if (
      args.recipients.some((recipient) => {
        return recipient.userId === args.userId;
      })
    ) {
      return { status: "self" as const };
    }
    const resolved = await set(resolveOwnedArtifactAccessTarget$, args, signal);
    if (!resolved || resolved.targetKind === "legacy-html-deployment") {
      return { status: "not_found" as const };
    }

    if (resolved.currentVisibility === "public") {
      return {
        status: args.expectedPolicy ? "conflict" : "not_found",
      } as const;
    }

    const invitationContext = await set(
      artifactInvitationContext$,
      resolved,
      signal,
    );
    if (!invitationContext) {
      return { status: "not_found" as const };
    }
    const { resourceUrl, inviterName } = invitationContext;

    const recipients = deduplicateShareRecipients(args.recipients);
    const grants = parseRawRows(
      object({
        user_id: string(),
        email: string(),
        role: artifactShareRoleSchema,
        inserted: boolean(),
      }),
      await set(writeDb$).execute(
        invitationGrantsQuery(resolved, args, recipients),
      ),
    );
    signal.throwIfAborted();
    if (grants.length !== recipients.length) {
      return {
        status: args.expectedPolicy ? "conflict" : "not_found",
      } as const;
    }
    const invitations = grants
      .filter((grant) => {
        return grant.inserted;
      })
      .map((grant) => {
        return buildArtifactInvitationEmail({
          target: resolved,
          email: grant.email,
          role: grant.role,
          inviterName,
          resourceUrl,
        });
      });
    return {
      status: "ok" as const,
      grantedCount: grants.length,
      grants,
      invitations,
    };
  },
);

export const addArtifactShare$ = command(
  async (
    { set },
    args: OwnedArtifactOwner & {
      readonly recipient: ArtifactShareAccount;
      readonly role?: ArtifactShareRole;
    },
    signal: AbortSignal,
  ) => {
    const result = await set(
      addArtifactShares$,
      { ...args, recipients: [args.recipient] },
      signal,
    );
    if (result.status !== "ok") {
      return {
        status: result.status === "self" ? "self" : "not_found",
      } as const;
    }
    const [grant] = result.grants;
    if (!grant || grant.user_id !== args.recipient.userId) {
      throw new Error("Artifact grant does not match the requested recipient");
    }
    return {
      status: "ok" as const,
      share: { ...args.recipient, role: grant.role },
      invitation: result.invitations[0] ?? null,
    };
  },
);

export const addArtifactEmailInvitation$ = command(
  async (
    { set },
    args: OwnedArtifactOwner & {
      readonly email: string;
      readonly role?: ArtifactShareRole;
    },
    signal: AbortSignal,
  ) => {
    const resolved = await set(resolveOwnedArtifactAccessTarget$, args, signal);
    if (
      !resolved ||
      resolved.targetKind === "legacy-html-deployment" ||
      resolved.currentVisibility === "public"
    ) {
      return null;
    }
    const context = await set(artifactInvitationContext$, resolved, signal);
    if (!context) {
      return null;
    }
    const db = set(writeDb$);
    const [invitation] = await db
      .insert(artifactEmailInvitations)
      .select(
        db
          .select({
            id: sql`${artifactEmailInvitations.id.default}`
              .mapWith(artifactEmailInvitations.id)
              .as("id"),
            orgId: artifacts.orgId,
            artifactId: artifacts.id,
            email: sql`${args.email}::text`
              .mapWith(artifactEmailInvitations.email)
              .as("email"),
            role: sql`${args.role ?? "viewer"}::varchar`
              .mapWith(artifactEmailInvitations.role)
              .as("role"),
            createdAt: sql`${artifactEmailInvitations.createdAt.default}`
              .mapWith(artifactEmailInvitations.createdAt)
              .as("created_at"),
          })
          .from(artifacts)
          .where(manageableNonPublicArtifactWhere(resolved)),
      )
      .onConflictDoUpdate({
        target: [
          artifactEmailInvitations.artifactId,
          artifactEmailInvitations.email,
        ],
        set: {
          role: sql`coalesce(${args.role ?? null}::varchar, ${artifactEmailInvitations.role})`,
        },
      })
      .returning({
        id: artifactEmailInvitations.id,
        email: artifactEmailInvitations.email,
        role: artifactEmailInvitations.role,
        inserted: sql`(xmax = 0)`.mapWith(pgBooleanDecoder),
      });
    signal.throwIfAborted();
    if (!invitation) {
      return null;
    }
    return {
      invitation: {
        invitationId: invitation.id,
        email: invitation.email,
        role: invitation.role,
      },
      email: invitation.inserted
        ? buildArtifactInvitationEmail({
            target: resolved,
            email: invitation.email,
            role: invitation.role,
            ...context,
          })
        : null,
    };
  },
);

export const changeArtifactEmailInvitation$ = command(
  async (
    { set },
    args: OwnedArtifactOwner & {
      readonly invitationId: string;
      readonly role?: ArtifactShareRole;
    },
    signal: AbortSignal,
  ) => {
    const resolved = await set(resolveOwnedArtifactAccessTarget$, args, signal);
    if (
      !resolved ||
      resolved.targetKind === "legacy-html-deployment" ||
      resolved.currentVisibility === "public"
    ) {
      return null;
    }
    const db = set(writeDb$);
    const condition = and(
      eq(artifactEmailInvitations.id, args.invitationId),
      eq(artifactEmailInvitations.artifactId, resolved.artifactId),
      eq(artifactEmailInvitations.orgId, args.orgId),
      exists(
        db
          .select({ id: artifacts.id })
          .from(artifacts)
          .where(manageableNonPublicArtifactWhere(resolved)),
      ),
    );
    const [changed] = args.role
      ? await db
          .update(artifactEmailInvitations)
          .set({ role: args.role })
          .where(condition)
          .returning({ role: artifactEmailInvitations.role })
      : await db
          .delete(artifactEmailInvitations)
          .where(condition)
          .returning({ role: artifactEmailInvitations.role });
    signal.throwIfAborted();
    return changed ?? null;
  },
);

const mutateArtifactShare$ = command(
  async (
    { set },
    args: OwnedArtifactOwner & {
      readonly targetUserId: string;
      readonly role?: ArtifactShareRole;
    },
    signal: AbortSignal,
  ) => {
    const resolved = await set(resolveOwnedArtifactAccessTarget$, args, signal);
    if (
      !resolved ||
      resolved.targetKind === "legacy-html-deployment" ||
      resolved.currentVisibility === "public"
    ) {
      return null;
    }
    const db = set(writeDb$);
    const condition = and(
      eq(artifactShares.artifactId, resolved.artifactId),
      eq(artifactShares.orgId, resolved.orgId),
      eq(artifactShares.userId, args.targetUserId),
      exists(
        db
          .select({ id: artifacts.id })
          .from(artifacts)
          .where(manageableNonPublicArtifactWhere(resolved)),
      ),
    );
    const [share] = args.role
      ? await db
          .update(artifactShares)
          .set({ role: args.role })
          .where(condition)
          .returning({ role: artifactShares.role })
      : await db
          .delete(artifactShares)
          .where(condition)
          .returning({ role: artifactShares.role });
    signal.throwIfAborted();
    return share ?? null;
  },
);

export const changeArtifactShareRole$ = command(
  async (
    { set },
    args: OwnedArtifactOwner & {
      targetUserId: string;
      role: ArtifactShareRole;
    },
    signal: AbortSignal,
  ) => {
    return await set(mutateArtifactShare$, args, signal);
  },
);

export const removeArtifactShare$ = command(
  async (
    { set },
    args: OwnedArtifactOwner & { readonly targetUserId: string },
    signal: AbortSignal,
  ): Promise<{ readonly removed: string } | null> => {
    return (await set(mutateArtifactShare$, args, signal))
      ? { removed: args.targetUserId }
      : null;
  },
);
