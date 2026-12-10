import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import type { HostedSiteVisibility } from "@okouai/api-contracts/contracts/hosted-site-access";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { artifactFavorites } from "@okouai/db/schema/artifact-favorite";
import { db$ } from "../external/db";
import { readFavoriteArtifact$ } from "./artifact-favorite-access.service";
import {
  createArtifactFavorite$,
  removeArtifactFavorite$,
} from "./artifact-favorites.service";
import { getMemberRoleAndUpdateCache$ } from "./auth.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import type { HostedSiteViewer } from "./hosted-site-sessions.service";

/** The site's current policy, as read by `readHostedSitePolicy$`. */
interface FavoriteSitePolicy {
  readonly site: { readonly orgId: string; readonly userId: string };
  readonly artifactId: string | null;
  readonly visibility: HostedSiteVisibility;
}

interface FavoriteTarget {
  readonly viewer: HostedSiteViewer;
  readonly policy: FavoriteSitePolicy;
}

const libraryEnabled$ = command(
  async ({ set }, orgId: string, userId: string, signal: AbortSignal) => {
    const context = await set(
      loadUserFeatureSwitchContext$,
      orgId,
      userId,
      signal,
    );
    return isFeatureEnabled(FeatureSwitchKey.ArtifactLibrary, context);
  },
);

const isWorkspaceMember$ = command(
  async ({ set }, orgId: string, userId: string, signal: AbortSignal) => {
    const membership = await set(
      getMemberRoleAndUpdateCache$,
      orgId,
      userId,
      signal,
    );
    return membership.kind === "member";
  },
);

/**
 * The collection that holds this viewer's favorite of the site, if any. The
 * switch comes before membership, so a viewer without the library never waits
 * on a workspace lookup.
 */
const favoriteCollection$ = command(
  async ({ set }, { viewer, policy }: FavoriteTarget, signal: AbortSignal) => {
    const { userId } = viewer;
    const openOrgId =
      viewer.orgId && (await set(libraryEnabled$, viewer.orgId, userId, signal))
        ? viewer.orgId
        : null;
    // A site shared with its workspace, like the owner's own site, is
    // collected in that workspace by its members.
    if (policy.visibility === "organization" || policy.site.userId === userId) {
      const siteOrgId = policy.site.orgId;
      const siteLibrary =
        siteOrgId === viewer.orgId
          ? openOrgId !== null
          : await set(libraryEnabled$, siteOrgId, userId, signal);
      if (!siteLibrary && !openOrgId) {
        return null;
      }
      if (await set(isWorkspaceMember$, siteOrgId, userId, signal)) {
        // Its members collect it there or nowhere.
        return siteLibrary ? { orgId: siteOrgId, userId } : null;
      }
    }
    // A personal share is collected in the workspace the viewer has open in
    // the App. It comes from the Clerk session rather than a workspace token,
    // so confirm the membership like other indirectly named workspaces.
    return openOrgId &&
      (await set(isWorkspaceMember$, openOrgId, userId, signal))
      ? { orgId: openOrgId, userId }
      : null;
  },
);

/**
 * Call only after the viewer's delivery access to this site was allowed. It
 * reads only the viewer's own favorite, so it needs no further authority.
 */
export const hostedSiteFavoriteState$ = command(
  async ({ get, set }, target: FavoriteTarget, signal: AbortSignal) => {
    const { artifactId } = target.policy;
    if (!artifactId) {
      return null;
    }
    const collection = await set(favoriteCollection$, target, signal);
    if (!collection) {
      return null;
    }
    const [favorite] = await get(db$)
      .select({ artifactId: artifactFavorites.artifactId })
      .from(artifactFavorites)
      .where(
        and(
          eq(artifactFavorites.orgId, collection.orgId),
          eq(artifactFavorites.userId, collection.userId),
          eq(artifactFavorites.artifactId, artifactId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    return { favorited: favorite !== undefined };
  },
);

export const setHostedSiteFavorite$ = command(
  async (
    { set },
    args: FavoriteTarget & { readonly favorited: boolean },
    signal: AbortSignal,
  ) => {
    const { artifactId } = args.policy;
    if (!artifactId) {
      return { status: "not_found" as const };
    }
    const collection = await set(favoriteCollection$, args, signal);
    if (!collection) {
      return { status: "unavailable" as const };
    }
    const favorite = { ...collection, artifactId };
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
