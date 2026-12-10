import { command } from "ccstate";
import { and, eq, isNull } from "drizzle-orm";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifacts } from "@okouai/db/schema/artifact";
import { artifactFavorites } from "@okouai/db/schema/artifact-favorite";
import { db$ } from "../external/db";
import { readFavoriteArtifact$ } from "./artifact-favorite-access.service";
import {
  createArtifactFavorite$,
  removeArtifactFavorite$,
} from "./artifact-favorites.service";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { siteArtifactIdentityPredicate } from "./hosted-site-artifact.service";
import type { HostedSiteViewer } from "./hosted-site-sessions.service";

function siteCatalogEntry(siteId: string) {
  return and(
    siteArtifactIdentityPredicate(siteId),
    isNull(artifacts.deletedAt),
  );
}

/** Favorites belong to the workspace the viewer has open in the App. */
const favoriteCollection$ = command(
  async ({ set }, viewer: HostedSiteViewer, signal: AbortSignal) => {
    if (!viewer.orgId) {
      return null;
    }
    const context = await set(
      loadUserFeatureSwitchContext$,
      viewer.orgId,
      viewer.userId,
      signal,
    );
    return isFeatureEnabled(FeatureSwitchKey.ArtifactLibrary, context)
      ? { orgId: viewer.orgId, userId: viewer.userId }
      : null;
  },
);

/**
 * Call only after the viewer's delivery access to this site was allowed. It
 * reads only the viewer's own favorite, so it needs no further authority.
 */
export const hostedSiteFavoriteState$ = command(
  async (
    { get, set },
    args: { readonly viewer: HostedSiteViewer; readonly siteId: string },
    signal: AbortSignal,
  ) => {
    const collection = await set(favoriteCollection$, args.viewer, signal);
    if (!collection) {
      return null;
    }
    const [site] = await get(db$)
      .select({ favoriteId: artifactFavorites.artifactId })
      .from(artifacts)
      .leftJoin(
        artifactFavorites,
        and(
          eq(artifactFavorites.artifactId, artifacts.id),
          eq(artifactFavorites.orgId, collection.orgId),
          eq(artifactFavorites.userId, collection.userId),
        ),
      )
      .where(siteCatalogEntry(args.siteId))
      .limit(1);
    signal.throwIfAborted();
    return site ? { favorited: site.favoriteId !== null } : null;
  },
);

export const setHostedSiteFavorite$ = command(
  async (
    { get, set },
    args: {
      readonly viewer: HostedSiteViewer;
      readonly siteId: string;
      readonly favorited: boolean;
    },
    signal: AbortSignal,
  ) => {
    const collection = await set(favoriteCollection$, args.viewer, signal);
    if (!collection) {
      return { status: "unavailable" as const };
    }
    // The workspace comes from the Clerk session rather than a workspace
    // token, so confirm the membership like other indirectly named workspaces.
    const membership = await set(
      getMemberRoleAndUpdateCache$,
      collection.orgId,
      collection.userId,
      signal,
    );
    if (membership.kind !== "member") {
      return { status: "unavailable" as const };
    }
    const [artifact] = await get(db$)
      .select({ id: artifacts.id })
      .from(artifacts)
      .where(siteCatalogEntry(args.siteId))
      .limit(1);
    signal.throwIfAborted();
    if (!artifact) {
      return { status: "not_found" as const };
    }
    const favorite = { ...collection, artifactId: artifact.id };
    if (!args.favorited) {
      await set(removeArtifactFavorite$, favorite, signal);
      return { status: "ok" as const, favorited: false };
    }
    // The same current-version authority as favoriting from the App.
    if (!(await set(readFavoriteArtifact$, favorite, signal))) {
      return { status: "not_found" as const };
    }
    await set(createArtifactFavorite$, favorite, signal);
    return { status: "ok" as const, favorited: true };
  },
);
