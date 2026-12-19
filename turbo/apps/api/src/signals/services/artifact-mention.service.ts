import { artifactReferencePath } from "@okouai/api-contracts/contracts/artifact-references";
import type { ArtifactChatReference } from "@okouai/api-contracts/contracts/artifact-catalog";
import {
  artifacts,
  imageArtifacts,
  presentationArtifacts,
} from "@okouai/db/schema/artifact";
import { files } from "@okouai/db/schema/file";
import { projects } from "@okouai/db/schema/project";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import {
  hostedDeployments,
  hostedSites,
  privateHostedDeployments,
} from "@okouai/db/runtime/hosted-site";
import {
  and,
  eq,
  inArray,
  isNotNull,
  isNull,
  notLike,
  or,
  sql,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { command, computed, type Computed } from "ccstate";
import { env } from "../../lib/env";
import { apiBackendUrl } from "../../lib/api-backend-url";
import {
  nullableDriverValueDecoder,
  pgTextDecoder,
} from "../../lib/db-structured-result";
import { db$ } from "../external/db";

interface ArtifactMentionActor {
  readonly orgId: string;
  readonly userId: string;
}

function artifactMentionResourceSelection() {
  // Flat, explicitly aliased identities preserve their origin through the
  // subquery; catalog, file, Site and deployment UUIDs are never interchangeable.
  return {
    artifactId: sql`${artifacts.id}`.mapWith(artifacts.id).as("artifact_id"),
    projectId: chatThreads.projectId,
    fileId: sql`${files.id}`
      .mapWith(nullableDriverValueDecoder(pgTextDecoder))
      .as("file_id"),
    storageKey: files.storageKey,
    filename: files.filename,
    siteId: sql`${hostedSites.id}`
      .mapWith(nullableDriverValueDecoder(pgTextDecoder))
      .as("site_id"),
    activeDeploymentId: hostedSites.activeDeploymentId,
    deploymentId: sql`${hostedDeployments.id}`
      .mapWith(nullableDriverValueDecoder(pgTextDecoder))
      .as("deployment_id"),
    deploymentStatus: sql`${hostedDeployments.status}`
      .mapWith(nullableDriverValueDecoder(pgTextDecoder))
      .as("deployment_status"),
    privateDeploymentId: sql`${privateHostedDeployments.id}`
      .mapWith(nullableDriverValueDecoder(pgTextDecoder))
      .as("private_deployment_id"),
    privateDeploymentStatus: sql`${privateHostedDeployments.status}`
      .mapWith(nullableDriverValueDecoder(pgTextDecoder))
      .as("private_deployment_status"),
    privateDeploymentAccess:
      sql`${privateHostedDeployments.manifest}->>'access'`
        .mapWith(nullableDriverValueDecoder(pgTextDecoder))
        .as("private_deployment_access"),
  };
}

function artifactMentionRowsQuery(
  actor: ArtifactMentionActor,
  ids: readonly string[],
) {
  const qb = new QueryBuilder();
  return qb
    .select(artifactMentionResourceSelection())
    .from(artifacts)
    .innerJoin(
      chatThreads,
      and(
        eq(chatThreads.id, artifacts.chatThreadId),
        eq(chatThreads.userId, actor.userId),
        eq(chatThreads.orgId, actor.orgId),
        eq(chatThreads.hidden, false),
      ),
    )
    .leftJoin(
      projects,
      and(
        eq(projects.id, chatThreads.projectId),
        eq(projects.userId, actor.userId),
        eq(projects.orgId, actor.orgId),
      ),
    )
    .leftJoin(
      imageArtifacts,
      and(
        eq(artifacts.kind, "image"),
        eq(imageArtifacts.id, artifacts.entityId),
      ),
    )
    .leftJoin(
      files,
      and(
        or(
          and(eq(artifacts.kind, "file"), eq(files.id, artifacts.entityId)),
          and(eq(artifacts.kind, "image"), eq(files.id, imageArtifacts.fileId)),
        ),
        eq(files.ownerUserId, actor.userId),
        eq(files.orgId, actor.orgId),
        isNull(files.deletedAt),
      ),
    )
    .leftJoin(
      presentationArtifacts,
      and(
        eq(artifacts.kind, "presentation"),
        eq(presentationArtifacts.id, artifacts.entityId),
      ),
    )
    .leftJoin(
      hostedSites,
      and(
        or(
          and(
            eq(artifacts.kind, "hosted-site"),
            eq(hostedSites.id, artifacts.entityId),
          ),
          and(
            eq(artifacts.kind, "presentation"),
            eq(hostedSites.id, presentationArtifacts.hostedSiteId),
          ),
        ),
        eq(hostedSites.userId, actor.userId),
        eq(hostedSites.orgId, actor.orgId),
        isNull(hostedSites.deletedAt),
      ),
    )
    .leftJoin(
      hostedDeployments,
      and(
        eq(hostedDeployments.id, hostedSites.activeDeploymentId),
        eq(hostedDeployments.siteId, hostedSites.id),
        eq(hostedDeployments.orgId, actor.orgId),
      ),
    )
    .leftJoin(
      privateHostedDeployments,
      and(
        eq(privateHostedDeployments.siteId, hostedSites.id),
        eq(privateHostedDeployments.userId, actor.userId),
        eq(privateHostedDeployments.orgId, actor.orgId),
        or(
          eq(privateHostedDeployments.url, artifacts.sourceUrl),
          eq(privateHostedDeployments.artifactUrl, artifacts.sourceUrl),
        ),
      ),
    )
    .where(
      and(
        inArray(artifacts.id, ids),
        eq(artifacts.orgId, actor.orgId),
        eq(artifacts.authorUserId, actor.userId),
        notLike(artifacts.logicalKey, "shared-thread:%"),
        isNull(artifacts.deletedAt),
        or(isNull(chatThreads.projectId), isNotNull(projects.id)),
      ),
    );
}

interface ResourceRow {
  readonly artifactId: string;
  readonly fileId: string | null;
  readonly storageKey: string | null;
  readonly filename: string | null;
  readonly siteId: string | null;
  readonly activeDeploymentId: string | null;
  readonly deploymentId: string | null;
  readonly deploymentStatus: string | null;
  readonly privateDeploymentId: string | null;
  readonly privateDeploymentStatus: string | null;
  readonly privateDeploymentAccess: string | null;
}

function artifactMentionResource(row: ResourceRow | undefined): string | null {
  if (row?.fileId && row.storageKey && row.filename) {
    return row.storageKey.startsWith("private-artifacts/")
      ? new URL(artifactReferencePath(row.fileId, row.filename), env("APP_URL"))
          .href
      : new URL(`/api/web/file-url?file_id=${row.fileId}`, apiBackendUrl())
          .href;
  }
  if (!row?.siteId) {
    return null;
  }
  if (row.activeDeploymentId !== null && !row.deploymentId) {
    throw new Error("Hosted site has an invalid public deployment binding");
  }
  if (
    row.privateDeploymentId &&
    row.privateDeploymentAccess !== "owner-private-v1"
  ) {
    throw new Error("Private hosted deployment has an invalid access policy");
  }
  const deploymentId = row.privateDeploymentId
    ? row.privateDeploymentStatus === "ready"
      ? row.privateDeploymentId
      : null
    : row.deploymentStatus === "ready"
      ? row.deploymentId
      : null;
  return deploymentId
    ? new URL(artifactReferencePath(deploymentId, "index.html"), env("APP_URL"))
        .href
    : null;
}

/** Resolve a catalog ID to its current backing reference only on demand. */
export function artifactReferenceById(
  actor$: Computed<ArtifactMentionActor>,
  params$: Computed<{ artifactId: string }>,
) {
  return computed(async (get) => {
    const [row] = await get(db$)
      .select()
      .from(
        artifactMentionRowsQuery(get(actor$), [get(params$).artifactId]).as(
          "artifact_mention_resources",
        ),
      );
    return artifactMentionResource(row);
  });
}

export const readArtifactChatReferences$ = command(
  async (
    { get },
    actor: ArtifactMentionActor,
    ids: readonly string[],
    signal: AbortSignal,
  ): Promise<ReadonlyMap<string, ArtifactChatReference>> => {
    const references = new Map<string, ArtifactChatReference>();
    if (ids.length === 0) {
      return references;
    }
    const rows = await get(db$)
      .select()
      .from(
        artifactMentionRowsQuery(actor, ids).as("artifact_chat_references"),
      );
    signal.throwIfAborted();
    for (const row of rows) {
      if (artifactMentionResource(row)) {
        references.set(row.artifactId, { projectId: row.projectId });
      }
    }
    return references;
  },
);
