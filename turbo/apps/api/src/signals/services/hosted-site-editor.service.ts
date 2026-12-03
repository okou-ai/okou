import { command } from "ccstate";
import { and, eq, isNull, ne, notExists, or } from "drizzle-orm";
import { alias } from "drizzle-orm/pg-core";
import { artifacts } from "@okouai/db/schema/artifact";
import { artifactContentEdits } from "@okouai/db/schema/artifact-share";
import { hostedDeployments, hostedSites } from "@okouai/db/runtime/hosted-site";
import type { HostedSitePrepareRequest } from "@okouai/api-contracts/contracts/host";
import { db$, writeDb$ } from "../external/db";
import { artifactEditorAccess } from "./artifact-editor-access";
import { recordArtifactEditorVisit$ } from "./artifact-content-edits.service";
import { siteArtifactIdentityPredicate } from "./hosted-site-artifact.service";
import {
  completeHostedSiteDeployment$,
  prepareHostedSiteDeployment$,
} from "./host.service";
import { consumeHostedSiteSharingQuota$ } from "./hosted-site-sharing-quota.service";
import { rejectSuspendedOrg$ } from "./org-suspension.service";

interface Publisher {
  readonly userId: string;
  readonly orgId: string;
  readonly runId?: string;
}

const sharedHostedSiteForPublication$ = command(
  async (
    { get },
    actor: Publisher,
    body: HostedSitePrepareRequest,
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const preferred = alias(hostedSites, "workspace_preferred_site");
    // A bare public slug can update a site already shared into the library.
    // A conflicting local preferred name keeps its usual allocation semantics.
    const localName = db
      .select({ id: preferred.id })
      .from(preferred)
      .where(
        and(
          eq(preferred.orgId, actor.orgId),
          eq(preferred.requestedSlug, body.site),
          eq(preferred.linkLayoutSegment, "okou"),
          isNull(preferred.deletedAt),
          ne(preferred.id, hostedSites.id),
        ),
      );
    const [site] = await db
      .select({
        id: hostedSites.id,
        orgId: hostedSites.orgId,
        userId: hostedSites.userId,
        publicSlug: hostedSites.publicSlug,
        revision: hostedDeployments.id,
        spaFallback: hostedDeployments.spaFallback,
        artifactId: artifacts.id,
        title: artifacts.title,
        kind: artifacts.kind,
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
      .innerJoin(
        artifacts,
        and(
          siteArtifactIdentityPredicate(hostedSites.id),
          eq(artifacts.orgId, hostedSites.orgId),
          eq(artifacts.authorUserId, hostedSites.userId),
        ),
      )
      .where(
        and(
          eq(hostedSites.linkLayoutSegment, "okou"),
          isNull(hostedSites.deletedAt),
          eq(hostedSites.publicSlug, body.site),
          body.baseDeploymentId
            ? undefined
            : and(
                or(
                  ne(hostedSites.orgId, actor.orgId),
                  ne(hostedSites.userId, actor.userId),
                ),
                notExists(localName),
              ),
          artifactEditorAccess(actor, !body.baseDeploymentId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return site;
  },
);

export const prepareHostedPublication$ = command(
  async (
    { set },
    actor: Publisher,
    body: HostedSitePrepareRequest,
    signal: AbortSignal,
  ) => {
    const site = await set(
      sharedHostedSiteForPublication$,
      actor,
      body,
      signal,
    );
    if (body.baseDeploymentId && site?.revision !== body.baseDeploymentId) {
      return {
        status: "conflict" as const,
        message:
          "The shared site or its edit permission changed. Clone the current version before publishing.",
      };
    }
    if (!site) {
      if (!body.title) {
        return {
          status: "bad_request" as const,
          message: "A site title is required for publication",
        };
      }
      return set(
        prepareHostedSiteDeployment$,
        { ...actor, body: { ...body, title: body.title } },
        signal,
      );
    }
    if (
      body.requirePrivateArtifact ||
      body.visibility !== undefined ||
      body.slugSuffix !== undefined
    ) {
      return {
        status: "bad_request" as const,
        message:
          "Publish shared content without visibility or slug options. Only the owner can manage sharing and the site address.",
      };
    }
    if (
      site.orgId !== actor.orgId &&
      (await set(rejectSuspendedOrg$, site.orgId, signal))
    ) {
      return { status: "suspended" as const };
    }
    if (
      await set(
        consumeHostedSiteSharingQuota$,
        {
          kind: "content-edit",
          orgId: site.orgId,
          userId: actor.userId,
          artifactId: site.artifactId,
        },
        signal,
      )
    ) {
      return { status: "rate_limited" as const };
    }
    const prepared = await set(
      prepareHostedSiteDeployment$,
      {
        editSiteId: site.id,
        orgId: site.orgId,
        userId: site.userId,
        body: {
          site: site.publicSlug,
          title: site.title,
          artifactKind:
            site.kind === "presentation" ? "presentation-html" : "hosted-site",
          spaFallback: site.spaFallback,
          files: body.files,
          preview: body.preview,
        },
      },
      signal,
    );
    if (prepared.status !== "ok") {
      return prepared;
    }
    const deploymentId = prepared.body.deploymentId;
    await set(writeDb$)
      .insert(artifactContentEdits)
      .values({
        id: deploymentId,
        artifactId: site.artifactId,
        baseRevision: site.revision,
        editorUserId: actor.userId,
        targetId: deploymentId,
        sizeBytes: body.files.reduce((sum, file) => {
          return sum + file.size;
        }, 0),
      });
    signal.throwIfAborted();
    return {
      status: "ok" as const,
      body: { ...prepared.body, baseDeploymentId: site.revision },
    };
  },
);

export const completeHostedPublication$ = command(
  async (
    { get, set },
    actor: Publisher,
    deploymentId: string,
    signal: AbortSignal,
  ) => {
    const db = get(db$);
    const [edit] = await db
      .select()
      .from(artifactContentEdits)
      .where(
        and(
          eq(artifactContentEdits.id, deploymentId),
          eq(artifactContentEdits.targetId, deploymentId),
        ),
      );
    signal.throwIfAborted();
    if (!edit) {
      return set(
        completeHostedSiteDeployment$,
        { ...actor, deploymentId },
        signal,
      );
    }
    const unavailable = {
      status: "not_found" as const,
      message: "Hosted deployment not found",
    };
    if (edit.editorUserId !== actor.userId) {
      return unavailable;
    }
    const [owner] = await db
      .select({ userId: artifacts.authorUserId, orgId: artifacts.orgId })
      .from(artifacts)
      .where(
        and(eq(artifacts.id, edit.artifactId), artifactEditorAccess(actor)),
      );
    signal.throwIfAborted();
    if (!owner) {
      return unavailable;
    }
    if (
      owner.orgId !== actor.orgId &&
      (await set(rejectSuspendedOrg$, owner.orgId, signal))
    ) {
      return { status: "suspended" as const };
    }
    const completed = await set(
      completeHostedSiteDeployment$,
      {
        ...owner,
        deploymentId,
        edit: {
          editId: edit.id,
          artifactId: edit.artifactId,
          baseRevision: edit.baseRevision,
          editor: actor,
        },
      },
      signal,
    );
    if (completed.status === "ok") {
      await set(recordArtifactEditorVisit$, edit.artifactId, actor, signal);
    }
    return completed;
  },
);
