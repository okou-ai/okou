import { artifactMutation } from "./artifact-mutation";
import { command } from "ccstate";
import { and, eq, inArray } from "drizzle-orm";
import type { ArtifactCatalogDeleteRouteResponse } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifacts } from "@okouai/db/schema/artifact";
import { hostedSites } from "@okouai/db/runtime/hosted-site";

import { notConfigured, notFound } from "../../lib/error";
import {
  isSharedThreadArtifactLogicalKey,
  sharedThreadArtifactAuthorUserId,
} from "../../lib/shared-thread-artifact";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { resolveCatalogSiteId$ } from "./artifact-file-share-access.service";
import { deleteSharedThread$ } from "./shared-thread-artifacts.service";
import { deleteHostedSite$ } from "./host.service";
import { notifyArtifactCatalogChanged$ } from "./artifact-catalog.service";

interface ArtifactOwner {
  readonly userId: string;
  readonly orgId: string;
}

function ownedArtifactFilter(artifactId: string, owner: ArtifactOwner) {
  return and(
    eq(artifacts.id, artifactId),
    eq(artifacts.orgId, owner.orgId),
    inArray(artifacts.authorUserId, [
      owner.userId,
      sharedThreadArtifactAuthorUserId(owner.userId),
    ]),
  );
}

/**
 * Soft-delete an artifact from the Library catalog.
 *
 * Principle 4 (Library delete boundary): file-backed artifacts only mark
 * `artifacts.deleted_at`; the underlying `files` record and object bytes stay
 * intact so chat history remains readable by `(ownerUserId, orgId)`, while
 * non-owner visibility and per-user shares stop applying automatically.
 */
export const deleteArtifact$ = command(
  async (
    { get, set },
    args: ArtifactOwner & { readonly artifactId: string },
    signal: AbortSignal,
  ): Promise<ArtifactCatalogDeleteRouteResponse> => {
    const db = set(writeDb$);
    const ownership = ownedArtifactFilter(args.artifactId, args);
    const [artifact] = await db
      .select()
      .from(artifacts)
      .where(ownership)
      .limit(1);
    signal.throwIfAborted();
    if (!artifact) {
      return notFound("Artifact not found");
    }
    const deletedAt = artifact.deletedAt ?? nowDate();
    if (
      (artifact.kind === "hosted-site" || artifact.kind === "presentation") &&
      !artifact.deletedAt
    ) {
      const siteId = await set(
        resolveCatalogSiteId$,
        artifact.kind,
        artifact.entityId,
        signal,
      );
      if (!siteId) {
        return notFound("Artifact not found");
      }
      const [site] = await get(db$)
        .select({ publicSlug: hostedSites.publicSlug })
        .from(hostedSites)
        .where(
          and(
            eq(hostedSites.id, siteId),
            eq(hostedSites.userId, args.userId),
            eq(hostedSites.orgId, args.orgId),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      if (!site) {
        return notFound("Artifact not found");
      }
      const result = await set(
        deleteHostedSite$,
        { userId: args.userId, orgId: args.orgId, publicSlug: site.publicSlug },
        signal,
      );
      signal.throwIfAborted();
      if (result.status === "config_error") {
        return notConfigured(result.message);
      }
      if (result.status === "not_found") {
        return notFound("Artifact not found");
      }
    }
    if (isSharedThreadArtifactLogicalKey(artifact.logicalKey)) {
      await set(
        deleteSharedThread$,
        { id: artifact.entityId, userId: args.userId, orgId: args.orgId },
        signal,
      );
      signal.throwIfAborted();
    }
    const [deleted] = await db
      .update(artifacts)
      .set({ deletedAt, updatedAt: deletedAt })
      .where(ownership)
      .returning({
        streamSeq: artifactMutation(),
        id: artifacts.id,
        chatThreadId: artifacts.chatThreadId,
      });
    signal.throwIfAborted();
    if (deleted && !artifact.deletedAt) {
      await set(notifyArtifactCatalogChanged$, {
        ...deleted,
        authorUserId: args.userId,
        orgId: args.orgId,
      });
      signal.throwIfAborted();
    }
    return { status: 200, body: { deleted: true } };
  },
);
