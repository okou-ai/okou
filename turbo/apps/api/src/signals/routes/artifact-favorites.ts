import { command, computed } from "ccstate";
import { and, eq } from "drizzle-orm";
import { artifactFavoritesContract } from "@okouai/api-contracts/contracts/artifact-favorites";
import { artifactFavorites } from "@okouai/db/schema/artifact-favorite";
import { badRequestMessage, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { db$ } from "../external/db";
import type { RouteEntry } from "../route-entry";
import {
  favoriteArtifactIdFromUrl$,
  readFavoriteArtifact$,
} from "../services/artifact-favorite-access.service";
import {
  artifactFavoriteStatus,
  createArtifactFavorite$,
  listArtifactFavorites$,
  removeArtifactFavorite$,
} from "../services/artifact-favorites.service";

const statusInput$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(artifactFavoritesContract.status));
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    artifactIds: query.artifactIds.split(","),
  };
});
const status$ = artifactFavoriteStatus(statusInput$);

const readableFavoriteArtifactId$ = command(
  async (
    { set },
    auth: { readonly orgId: string; readonly userId: string },
    target: { readonly artifactId: string } | { readonly url: string },
    signal: AbortSignal,
  ) => {
    const artifactId =
      "artifactId" in target
        ? target.artifactId
        : await set(favoriteArtifactIdFromUrl$, target.url, signal);
    signal.throwIfAborted();
    if (
      !artifactId ||
      !(await set(readFavoriteArtifact$, { ...auth, artifactId }, signal))
    ) {
      return null;
    }
    return artifactId;
  },
);

const create$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const parsed = await get(bodyResultOf(artifactFavoritesContract.create));
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const artifactId = await set(
    readableFavoriteArtifactId$,
    auth,
    parsed.data,
    signal,
  );
  if (!artifactId) {
    return notFound("Artifact not found");
  }
  return {
    status: 200 as const,
    body: await set(
      createArtifactFavorite$,
      { orgId: auth.orgId, userId: auth.userId, artifactId },
      signal,
    ),
  };
});

const remove$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const { artifactId } = get(pathParamsOf(artifactFavoritesContract.remove));
  return {
    status: 200 as const,
    body: await set(
      removeArtifactFavorite$,
      { orgId: auth.orgId, userId: auth.userId, artifactId },
      signal,
    ),
  };
});

const list$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const query = get(queryOf(artifactFavoritesContract.list));
  const result = await set(
    listArtifactFavorites$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      includeChatReferences: auth.tokenType === "session",
      ...query,
    },
    signal,
  );
  signal.throwIfAborted();
  return result
    ? {
        status: 200 as const,
        body: {
          ...result,
          ...(query.projectId ? { projectId: query.projectId } : {}),
        },
      }
    : badRequestMessage("Favorite cursor does not match this query");
});

const readStatus$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const favorites = await get(status$);
  signal.throwIfAborted();
  return { status: 200 as const, body: { favorites } };
});

const resolve$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const artifactId = await set(
    readableFavoriteArtifactId$,
    auth,
    get(queryOf(artifactFavoritesContract.resolve)),
    signal,
  );
  if (!artifactId) {
    return notFound("Artifact not found");
  }
  const [favorite] = await get(db$)
    .select({ artifactId: artifactFavorites.artifactId })
    .from(artifactFavorites)
    .where(
      and(
        eq(artifactFavorites.orgId, auth.orgId),
        eq(artifactFavorites.userId, auth.userId),
        eq(artifactFavorites.artifactId, artifactId),
      ),
    )
    .limit(1);
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: { artifactId, favorited: favorite !== undefined },
  };
});

const get$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "private, no-store");
  const auth = get(organizationAuthContext$);
  const { artifactId } = get(pathParamsOf(artifactFavoritesContract.get));
  const artifact = await set(
    readFavoriteArtifact$,
    { ...auth, artifactId },
    signal,
  );
  signal.throwIfAborted();
  return artifact
    ? { status: 200 as const, body: artifact.detail }
    : notFound("Artifact not found");
});

const favoritesAuth = (
  requiredCapability: "artifact:write" | "artifact:read",
) => {
  return {
    requireOrganization: true,
    missingOrganizationStatus: 401 as const,
    requiredCapability,
  };
};

export const artifactFavoritesRoutes: readonly RouteEntry[] = [
  {
    route: artifactFavoritesContract.create,
    handler: authRoute(favoritesAuth("artifact:write"), create$),
  },
  {
    route: artifactFavoritesContract.remove,
    handler: authRoute(favoritesAuth("artifact:write"), remove$),
  },
  {
    route: artifactFavoritesContract.list,
    handler: authRoute(favoritesAuth("artifact:read"), list$),
  },
  {
    route: artifactFavoritesContract.status,
    handler: authRoute(favoritesAuth("artifact:read"), readStatus$),
  },
  {
    route: artifactFavoritesContract.resolve,
    handler: authRoute(favoritesAuth("artifact:read"), resolve$),
  },
  {
    route: artifactFavoritesContract.get,
    handler: authRoute(favoritesAuth("artifact:read"), get$),
  },
];
